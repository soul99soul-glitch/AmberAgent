package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessageAnnotation.VoiceCallSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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
    fun `failed refresh never writes over ready or legacy minutes`() = runTest {
        val original = VoiceCallSummary(
            callId = "id", keyPoints = listOf("已有的完整结论。"), title = "确认研发验收方案",
            overview = "已确认验收安排。", extractedTodos = listOf("发报告"), extractedMemories = listOf("个人偏好"),
            digestStatus = "ready",
        )
        val failed = VoiceCallPostCallSummarizer.summarize(
            Uuid.random(), makeLines(2) { "安排研发验收" }, manual = true,
            llmClient = VoiceCallDigestLlmClient { _, _, _ -> null },
        )
        assertEquals("failed", failed.digestStatus)
        for (old in listOf(original, original.copy(digestStatus = null))) {
            assertEquals(null, old.digestProgressUpdate("generating"))
            assertEquals(null, old.digestProgressUpdate(failed.digestStatus))
            val ready = VoiceCallPostCallSummarizer.parseLlmDigestResponse("""{"overview":"已调整验收日期。"}""")!!
            val updated = old.withDigest(ready, emptyList(), emptyList())
            assertEquals("已调整验收日期。", updated.overview)
            assertEquals(old.extractedTodos, updated.extractedTodos)
            assertEquals(old.extractedMemories, updated.extractedMemories)
        }
    }

    @Test
    fun `empty calls have no transcript and blank overview adds no markdown space`() {
        val empty = VoiceCallSummary("id")
        assertFalse(empty.hasTranscript)
        assertTrue(empty.copy(turnCount = 1).hasTranscript)
        assertTrue(empty.copy(previewLines = listOf("你好")).hasTranscript)
        val line = makeLines(1) { "你好" }.single()
        assertTrue(empty.copy(cascadedTranscript = listOf(
            VoiceCallSummary.TranscriptLine(line.messageId, line.role, line.text, line.createdAt),
        )).hasTranscript)
        assertEquals("# 通话纪要\n\n## 核心要点\n- 已确认", empty.copy(overview = "   ", keyPoints = listOf("已确认")).markdown())
    }

    @Test
    fun `json fence takes precedence and lenient trailing commas work without accepting broken json`() {
        val engine = VoiceCallPostCallSummarizer
        val raw = """{overview:"已确认上线时间。",key_points:["周五上线。",],}"""
        val parsed = engine.parseLlmDigestResponse("说明\n```json\n$raw\n```\n附注 {}")!!
        assertEquals("已确认上线时间。", parsed.overview)
        assertEquals(listOf("周五上线。"), parsed.keyPoints)
        assertEquals(parsed, engine.parseLlmDigestResponse(raw))
        assertEquals(null, engine.parseLlmDigestResponse("```json\n{broken\n- 假要点"))
        assertEquals(null, engine.parseLlmDigestResponse("{broken\n- 假要点"))
    }

    @Test
    fun `markdown braces numbers sections and generic titles preserve meaning`() {
        val engine = VoiceCallPostCallSummarizer
        for (text in listOf("1.5倍速播放", "-5度仍可运行")) {
            val result = engine.parseLlmDigestResponse(
                "# 通话纪要\n## 确认播放与温度安排\n## ACTION ITEMS\n- 检查配置\n## OvErViEw\n$text，使用 {参数}。\n## KEY POINTS\n1. 记录 {} 示例。\n•保留符号\n2、继续测试",
            )!!
            assertEquals("确认播放与温度安排", result.title)
            assertEquals("$text，使用 {参数}。", result.overview)
            assertEquals(listOf("检查配置"), result.todos)
            assertEquals(listOf("记录 {} 示例。", "保留符号", "继续测试"), result.keyPoints)
            assertEquals("$text，包含 { 符号", engine.parseLlmDigestResponse("# 测试场景\n$text，包含 { 符号")!!.overview)
        }
    }

    @Test
    fun `speaker cleaning precedes deduplication and title fallback uses a whole clause`() {
        val engine = VoiceCallPostCallSummarizer
        val result = engine.parseLlmDigestResponse(
            """{"title":"赵匡胤：语音通话","overview":"赵匡胤：确认下周项目验收安排，具体细节会在下次会议中继续讨论。",
               "key_points":["赵匡胤: 周五验收。","周五验收。"]}""", agentName = "赵匡胤",
        )!!
        assertEquals("确认下周项目验收安排", result.title)
        assertEquals("确认下周项目验收安排，具体细节会在下次会议中继续讨论。", result.overview)
        assertEquals(listOf("周五验收。"), result.keyPoints)
        assertEquals("确认车票预订时间", engine.parseLlmDigestResponse("# 语音通话纪要\n- 确认车票预订时间；再安排接送。")!!.title)
        assertEquals("产品评审会议安排", engine.parseLlmDigestResponse("# 赵匡胤：产品评审会议安排\n- 周五开会。", agentName = "赵匡胤")!!.title)
    }

    @Test
    fun `offline errors malformed output and timeout never fabricate minutes from any part of the call`() = runTest {
        val lines = makeLines(16) { "第 $it 轮讨论具体研发细节与验收标准" }
        val clients = listOf<VoiceCallDigestLlmClient?>(
            null,
            VoiceCallDigestLlmClient { _, _, _ -> error("offline") },
            VoiceCallDigestLlmClient { _, _, _ -> """{"key_points":["破损的响应"]""" },
            VoiceCallDigestLlmClient { _, _, _ -> "格式错误" },
            VoiceCallDigestLlmClient { _, _, _ -> delay(30_001); """{"key_points":["迟到的响应"]}""" },
        )
        for (client in clients) {
            val digest = VoiceCallPostCallSummarizer.summarize(Uuid.random(), lines, "赵匡胤", 540, client)
            assertEquals("failed", digest.digestStatus)
            assertTrue(digest.isEmpty)
            assertEquals(emptyList<String>(), digest.keyPoints)
            assertEquals(null, digest.overview)
            assertEquals(null, digest.title)
            assertFalse(Regex("聊到：|结论：|讨论：|开场：|赵匡胤：|研发细节").containsMatchIn(digest.toString()))
        }
        assertEquals(30_000L, testScheduler.currentTime)
    }

    @Test
    fun `structured and embedded aliases retain full sentences and remove duplicates and secrets`() {
        val point = "评审确认" + "先核对方案再安排上线，".repeat(10) + "最后由团队验收。"
        val json = """{"title":"确认项目上线验收安排","overview":"已确认验收顺序。","key_points":["讨论：$point","$point",""],
            "action_items":["明天发报告"],"memories":["偏好周五上线","验证码 123456"]}"""
        val expected = VoiceCallPostCallDigestResult(
            listOf(point), listOf("明天发报告"), listOf("偏好周五上线"), "确认项目上线验收安排", "已确认验收顺序。", "ready",
        )
        assertEquals(expected, VoiceCallPostCallSummarizer.parseLlmDigestResponse(json))
        for (key in listOf("keyPoints", "summary_points", "summaryPoints", "bullets")) {
            val alias = json.replace("title", "topic").replace("overview", "summary")
                .replace("key_points", key).replace("action_items", "actionItems").replace("memories", "facts")
            assertEquals(expected, VoiceCallPostCallSummarizer.parseLlmDigestResponse("以下为结果：\n```json\n$alias\n```"))
        }
    }

    @Test
    fun `markdown sections separate actions and copy excludes private memories`() {
        val digest = VoiceCallPostCallSummarizer.parseLlmDigestResponse(
            "# 确认项目上线验收安排\n团队决定分步上线。\n## 核心要点\n- 结论：先完成评审。\n**待办与后续**\n* 明天发报告",
        )!!
        val summary = VoiceCallSummary("id").withDigest(digest, listOf("明天发报告"), listOf("个人偏好"))
        assertEquals("# 确认项目上线验收安排\n\n团队决定分步上线。\n\n## 核心要点\n- 先完成评审。\n\n## 待办与后续\n- 明天发报告", summary.markdown())
    }

    @Test
    fun `legacy annotations render fully and empty records can be regenerated in place`() = runBlocking {
        val codec = VoiceCallSummary.serializer()
        for (key in listOf("summaryPoints", "bullets", "keyPoints")) {
            val old = Json.decodeFromString(codec, """{"callId":"id","$key":["原有的完整要点。"],"extractedTodos":["发邮件"]}""")
            assertEquals("ready", old.status)
            assertEquals("通话纪要", old.heading)
            assertEquals("# 通话纪要\n\n## 核心要点\n- 原有的完整要点。\n\n## 待办与后续\n- 发邮件", old.markdown())
        }
        var summary = Json.decodeFromString(codec, """{"callId":"id","durationSeconds":5}""")
        assertEquals("idle", summary.status)
        assertEquals("语音通话", summary.heading)
        val short = makeLines(1) { "订车票" }
        val engine = VoiceCallPostCallSummarizer
        val id = Uuid.random()
        assertEquals("idle", engine.summarize(id, short).digestStatus)
        var n = 0
        val client = VoiceCallDigestLlmClient { _, prompt, tokens ->
            assertTrue(tokens >= 900)
            assertTrue(prompt.contains("订车票"))
            n++
            """{"title":"确认车票预订相关事宜","overview":"第 $n 次整理。","key_points":["需要预订车票。"]}"""
        }
        for (state in listOf("idle", "failed", "ready")) {
            assertEquals(state, summary.status)
            val next = engine.initialStatus(short, manual = true, available = true)
            assertEquals("generating", next)
            summary = summary.digestProgressUpdate(next) ?: summary
            assertEquals(if (state == "ready") "ready" else "generating", summary.status)
            val result = engine.summarize(id, short, llmClient = client.takeUnless { state == "idle" }, manual = true)
            summary = if (result.digestStatus == "ready") summary.withDigest(result, emptyList(), emptyList())
                else summary.digestProgressUpdate(result.digestStatus) ?: summary
            assertEquals("id", summary.callId)
            assertEquals(5, summary.durationSeconds)
            assertEquals(summary, Json.decodeFromString(codec, Json.encodeToString(codec, summary)))
        }
        assertEquals("ready", summary.status)
        assertEquals("第 2 次整理。", summary.overview)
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
        val mapped = prompts.dropLast(1).joinToString("\n")
        lines.forEach { assertTrue(mapped.contains(it.text)) }
        assertEquals(5, digest.keyPoints.size)
        assertEquals(listOf("上线前完成回滚预案演练"), digest.todos)
    }

    @Test
    fun `failed reduce cannot turn partial segment results into a successful call`() = runTest {
        val lines = makeLines(20) { "讨论下周一的发布安排与验收标准。".repeat(4) }
        var reduced = false
        val digest = VoiceCallPostCallSummarizer.summarize(
            Uuid.random(), lines, singlePassCharLimit = 500, chunkCharLimit = 500,
            llmClient = VoiceCallDigestLlmClient { _, prompt, _ ->
                if ("各段摘要" in prompt) {
                    reduced = true
                    null
                } else """{"key_points":["已确认本段的验收标准。"]}"""
            },
        )
        assertTrue(reduced)
        assertEquals("failed", digest.digestStatus)
        assertTrue(digest.keyPoints.isEmpty())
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
