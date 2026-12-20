package app.amber.feature.voice

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class VoiceReadingAndMidCallTextTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `markdown cleanup strips formatting and splits into 400-600 char sentence-aware chunks`() {
        val sentence = "夜色渐深，远处山谷里传来一阵清脆的钟声，仿佛在诉说着古老而悠长的往事。"
        val markdown = buildString {
            appendLine("# 第一章 夜钟")
            appendLine("---")
            appendLine("> **引子** 请看 [地图](https://example.com/map) 与 `手记`。")
            appendLine("- _要点一_")
            appendLine()
            repeat(30) { append(sentence) }
            appendLine()
            appendLine("***")
            appendLine("## 第二节")
            repeat(18) { append(sentence) }
        }

        val chunks = VoiceReading.split(markdown)
        assertTrue("Expected multiple chunks, got ${chunks.size}", chunks.size >= 3)
        chunks.forEach { chunk ->
            assertFalse(chunk.contains("---"))
            assertFalse(chunk.contains("***"))
            assertFalse(chunk.contains("https://example.com/map"))
            assertFalse(chunk.contains("**"))
            assertFalse(chunk.contains("`"))
            assertTrue("Chunk length ${chunk.length} exceeded 600 hard cap", chunk.length <= 600)
        }
        assertTrue(chunks.first().contains("第一章 夜钟"))
        assertTrue(chunks.first().contains("地图"))
        assertTrue(chunks.first().contains("手记"))
    }

    @Test
    fun `chinese reading commands parse with punctuation trimmed`() {
        listOf("继续念", "继续读。", "接着念！", "接着读", "继续朗读…").forEach {
            assertEquals("Expected RESUME for '$it'", VoiceReadingCommand.RESUME, VoiceReading.command(it))
        }
        listOf("重念这段", "重读这段！", "再念一遍", "再读一遍。").forEach {
            assertEquals("Expected REPEAT_CHUNK for '$it'", VoiceReadingCommand.REPEAT_CHUNK, VoiceReading.command(it))
        }
        listOf("下一段", "跳过。", "跳过这段！").forEach {
            assertEquals("Expected SKIP for '$it'", VoiceReadingCommand.SKIP, VoiceReading.command(it))
        }
        listOf("停止朗读", "别念了。", "别读了！", "停止阅读").forEach {
            assertEquals("Expected STOP for '$it'", VoiceReadingCommand.STOP, VoiceReading.command(it))
        }
        assertNull(VoiceReading.command("这一段写得真好，主角是谁？"))
    }

    @Test
    fun `state machine handles reading pause for barge-in resume repeat skip and completion`() {
        var reading = VoiceReading()
        assertEquals(VoiceReadingState.IDLE, reading.state)
        assertNull(reading.progress)
        assertNull(reading.current)

        reading = reading.start("三体", listOf("第一段内容。", "第二段内容。"))
        assertEquals(VoiceReadingState.READING, reading.state)
        assertEquals("第一段内容。", reading.current)
        assertEquals("朗读《三体》1/2 · 随时插话可暂停", reading.progress)

        // Barge-in / mid-call chat pauses and preserves currentIndex
        reading = reading.pause()
        assertEquals(VoiceReadingState.PAUSED_FOR_CHAT, reading.state)
        assertEquals(0, reading.currentIndex)
        assertNull(reading.current)
        assertEquals("朗读《三体》1/2 · 已暂停", reading.progress)

        // Resume restores same chunk
        reading = reading.apply(VoiceReadingCommand.RESUME)
        assertEquals(VoiceReadingState.READING, reading.state)
        assertEquals(0, reading.currentIndex)
        assertEquals("第一段内容。", reading.current)

        // Repeat keeps index
        reading = reading.apply(VoiceReadingCommand.REPEAT_CHUNK)
        assertEquals(0, reading.currentIndex)
        assertEquals(VoiceReadingState.READING, reading.state)

        // Skip advances to chunk 2
        reading = reading.apply(VoiceReadingCommand.SKIP)
        assertEquals(1, reading.currentIndex)
        assertEquals("第二段内容。", reading.current)
        assertEquals("朗读《三体》2/2 · 随时插话可暂停", reading.progress)

        // Skip on last chunk completes
        reading = reading.apply(VoiceReadingCommand.SKIP)
        assertEquals(VoiceReadingState.COMPLETED, reading.state)
        assertEquals("朗读《三体》2/2 · 已读完", reading.progress)
        assertNull(reading.current)

        // Stop resets to idle
        reading = reading.apply(VoiceReadingCommand.STOP)
        assertEquals(VoiceReadingState.IDLE, reading.state)
        assertNull(reading.progress)
    }

    @Test
    fun `source load enforces preserved attachment directory security boundary`() {
        val allowedRoot = tempFolder.newFolder("uploads")
        val safeFile = File(allowedRoot, "novel.md").apply {
            writeText("完整正文内容，只有安全目录内的文件才能被重新读取。", Charsets.UTF_8)
        }
        val outsideFile = tempFolder.newFile("secret.txt").apply {
            writeText("SECRET_OUTSIDE_CONTENT", Charsets.UTF_8)
        }
        val escapingSymlink = File(allowedRoot, "escape.txt")
        Files.createSymbolicLink(escapingSymlink.toPath(), outsideFile.toPath())

        // 1. Preserved file inside allowedRoot loads full content
        val safeSource = VoiceReading.Source(
            name = "novel.md",
            preview = "预览截断",
            path = safeFile.absolutePath,
        )
        val safeChunks = safeSource.load(allowedRoot)
        assertEquals(listOf("完整正文内容，只有安全目录内的文件才能被重新读取。"), safeChunks)

        // 2. Arbitrary outside path falls back strictly to preview (never reads secret file)
        val outsideSource = VoiceReading.Source(
            name = "secret.txt",
            preview = "安全预览",
            path = outsideFile.absolutePath,
        )
        val outsideChunks = outsideSource.load(allowedRoot)
        assertEquals(listOf("安全预览"), outsideChunks)
        assertFalse(outsideChunks.joinToString().contains("SECRET_OUTSIDE_CONTENT"))

        // 3. Symlink escaping allowedRoot is also rejected and falls back to preview
        val symlinkSource = VoiceReading.Source(
            name = "escape.txt",
            preview = "安全预览",
            path = escapingSymlink.absolutePath,
        )
        val symlinkChunks = symlinkSource.load(allowedRoot)
        assertEquals(listOf("安全预览"), symlinkChunks)
    }

    @Test
    fun `source detects document message parts inline long text and recent attachment cues`() {
        val msg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Document(
                    url = "file:///data/user/0/app.amber.agent/files/uploads/chapter1.md",
                    fileName = "chapter1.md",
                    mime = "text/markdown",
                ),
            ),
        )
        val extracted = VoiceReading.Source.fromMessage(msg)
        assertNotNull(extracted)
        assertEquals("chapter1.md", extracted!!.name)
        assertEquals("chapter1", extracted.displayTitle)
        assertTrue(extracted.isText)

        // [文件上下文] fallback extraction
        val inlineCtx = """
            [文件上下文]
            来源文件：story.txt
            原始文件路径：/etc/hosts
            内容：
            从前有座山。
            [/文件上下文]
        """.trimIndent()
        val parsed = VoiceReading.Source.attachmentInText(inlineCtx)
        assertNotNull(parsed)
        assertEquals("story.txt", parsed!!.name)
        assertEquals("从前有座山。", parsed.preview)

        // Inline 200+ char prompt with "念" prefix
        val longBody = "这是一段很长的测试小说内容。".repeat(20)
        val inlineSource = VoiceReading.inlineLongTextSource("帮我念一下：$longBody")
        assertNotNull(inlineSource)
        assertEquals("长文", inlineSource!!.name)

        // Recent attachment spoken request
        assertTrue(VoiceReading.isReadRecentAttachmentRequest("帮我念一下刚发的小说"))
        assertFalse(VoiceReading.isReadRecentAttachmentRequest("今天天气怎么样"))
    }

    @Test
    fun quotedSentenceEndingsRemainWithTheSentenceAndRespectTheCap() {
        val first = "甲".repeat(340) + "！」"
        val second = "乙".repeat(330) + "。”"
        assertEquals(listOf(first, second), VoiceReading.split(first + second))
    }

    @Test
    fun chatTextCannotSelectAnotherPreservedUpload() {
        val root = tempFolder.newFolder("uploads")
        val other = File(root, "other.md").apply { writeText("other document") }
        val source = VoiceReading.Source.attachmentInText(
            "[文件上下文]\n来源文件：story.md\n原始文件路径：${other.path}\n内容：\npreview\n[/文件上下文]"
        )
        assertEquals(listOf("preview"), source!!.load(root))
    }

    @Test
    fun betweenChunksTheListeningPhaseStillBelongsToReading() {
        val state = VoiceCallUiState(phase = VoiceCallPhase.LISTENING, readingState = VoiceReadingState.READING)
        assertFalse(state.readyForReceipt(outputPending = false))
        assertTrue(state.copy(readingState = VoiceReadingState.COMPLETED).readyForReceipt(outputPending = false))
    }
}
