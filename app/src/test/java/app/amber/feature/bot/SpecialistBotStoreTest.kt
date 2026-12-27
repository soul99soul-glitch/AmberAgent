package app.amber.feature.bot

import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class SpecialistBotStoreTest {
    private lateinit var tempDir: File
    private lateinit var storageFile: File
    private var nowMs: Long = 1_796_000_000_000L

    @Before
    fun setUp() {
        tempDir = createTempDirectory("specialist-bot-store-test").toFile()
        storageFile = File(tempDir, "specialist_bots.json")
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    // A directory at the destination makes atomic replacement fail even in tests run as root.
    private fun withBlockedReplacement(block: () -> Unit) {
        val saved = File(tempDir, "saved.json")
        assertTrue(storageFile.renameTo(saved))
        assertTrue(storageFile.mkdir())
        try {
            block()
        } finally {
            assertTrue(storageFile.delete())
            assertTrue(saved.renameTo(storageFile))
        }
    }

    private val gif = java.util.Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==")

    @Test
    fun `legacy JSON with unknown fields defaults to emoji and never deletes external files`() {
        val unrelated = File(tempDir, "avatar-original.gif").apply { writeBytes(gif) }
        storageFile.writeText("""
            {"version":1,"future":true,"bots":[
                {"id":"old","name":"Old","avatarEmoji":"📚","conversationId":"a","newKey":123},
                {"id":"bad","name":"Bad","conversationId":"b","avatarPath":"${unrelated.absolutePath}"}
            ]}
        """.trimIndent())
        val store = SpecialistBotStore(storageFile)
        assertEquals("📚", store.findById("old")!!.avatarEmoji)
        assertNull(store.findById("old")!!.avatarPath)
        assertNull(store.findById("bad")!!.avatarPath)
        store.delete("bad")
        assertTrue(unrelated.isFile)
    }

    @Test
    fun `avatar survives reload and queued updates then replace clear and delete clean the private files`() = kotlinx.coroutines.runBlocking {
        val store = SpecialistBotStore(storageFile, asyncPersist = true)
        val bot = store.create("Writer", "Write", avatarEmoji = "📚", avatarBytes = gif)
        val original = File(bot.avatarPath!!)
        assertTrue(original.readBytes().contentEquals(gif))
        assertEquals(bot, SpecialistBotStore(storageFile).findById(bot.id))
        store.update(bot.id, tagline = "draft")
        assertEquals(original.path, store.findById(bot.id)!!.avatarPath)
        val replacement = File(store.update(bot.id, avatarBytes = gif)!!.avatarPath!!)
        assertFalse(original.exists())
        assertTrue(replacement.isFile)
        store.recordIncomingReply(bot.conversationId, "reply")
        val cleared = store.update(bot.id, clearAvatar = true)!!
        store.awaitFlushed()
        assertFalse(replacement.exists())
        assertNull(cleared.avatarPath)
        assertEquals("📚", cleared.avatarEmoji)
        assertEquals(cleared, SpecialistBotStore(storageFile).findById(bot.id))
        val last = File(store.update(bot.id, avatarBytes = gif)!!.avatarPath!!)
        store.delete(bot.id)
        assertFalse(last.exists())
        assertTrue(last.parentFile!!.listFiles()!!.isEmpty())
        assertTrue(SpecialistBotStore(storageFile).list().isEmpty())
    }

    @Test
    fun `a failed avatar commit preserves the old image and removes the staged file`() {
        val store = SpecialistBotStore(storageFile)
        val bot = store.create("Writer", "Write", avatarBytes = gif)
        val original = File(bot.avatarPath!!)
        withBlockedReplacement {
            assertThrows(IOException::class.java) { store.update(bot.id, avatarBytes = gif) }
            assertThrows(IOException::class.java) { store.update(bot.id, clearAvatar = true) }
            assertThrows(IOException::class.java) { store.delete(bot.id) }
        }
        assertEquals(listOf(original), original.parentFile!!.listFiles()!!.toList())
        assertEquals(bot, SpecialistBotStore(storageFile).findById(bot.id))
        assertEquals(bot, store.findById(bot.id))
    }

    @Test
    fun `persists create update delete atomically across reloads`() {
        val store = SpecialistBotStore(storageFile = storageFile, clock = { nowMs })
        val created = store.create(
            name = "管钱助手",
            instructions = "帮我记账、做月度预算复盘、识别异常开销。",
            avatarEmoji = "💰",
            tagline = "账单与预算管家",
        )
        assertTrue(storageFile.exists())
        assertEquals("管钱助手", created.name)
        assertEquals("💰", created.avatarEmoji)
        assertEquals("账单与预算管家", created.tagline)
        assertEquals(0, created.unreadCount)

        nowMs += 5_000L
        val updated = store.update(
            id = created.id,
            tagline = "每月账单复盘与省钱建议",
            instructions = "专注记账与预算管理，回复简洁直接。",
        )
        assertNotNull(updated)
        assertEquals("每月账单复盘与省钱建议", updated!!.tagline)

        // Reload from disk into a fresh store instance.
        val reloaded = SpecialistBotStore(storageFile = storageFile, clock = { nowMs })
        assertEquals(1, reloaded.list().size)
        val loadedBot = reloaded.findById(created.id)
        assertNotNull(loadedBot)
        assertEquals(created.conversationId, loadedBot!!.conversationId)
        assertEquals("每月账单复盘与省钱建议", loadedBot.tagline)
        assertEquals("专注记账与预算管理，回复简洁直接。", loadedBot.instructions)

        val deleted = reloaded.delete(created.id)
        assertNotNull(deleted)
        assertTrue(reloaded.list().isEmpty())
        assertNull(SpecialistBotStore(storageFile = storageFile).findById(created.id))
    }

    @Test
    fun `rejects reserved main names and duplicate specialist bot names`() {
        val store = SpecialistBotStore(storageFile = storageFile, clock = { nowMs })
        for (reserved in listOf("main", "MAIN", "主对话", "主化身")) {
            try {
                store.create(name = reserved, instructions = "test")
                fail("Expected reserved name '$reserved' to be rejected")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
        store.create(name = "日程助理", instructions = "安排日程")
        try {
            store.create(name = "日程助理", instructions = "重复名字")
            fail("Expected duplicate name to be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }

    @Test
    fun `failed profile writes keep published list and viewed conversation intact`() {
        val store = SpecialistBotStore(storageFile)
        val bot = store.create("Writer", "Write drafts")
        store.setActiveViewedConversation(bot.conversationId)
        store.recordIncomingReply(bot.conversationId, "First draft", messageId = "first")
        val before = store.bots.value

        withBlockedReplacement {
            assertThrows(IOException::class.java) { store.create("Editor", "Edit drafts") }
            assertThrows(IOException::class.java) { store.update(bot.id, name = "Author") }
            assertThrows(IOException::class.java) { store.delete(bot.id) }
            assertEquals(before, store.bots.value)
            assertEquals(bot.conversationId, store.activeViewedConversationId.value)
        }

        assertEquals(before, SpecialistBotStore(storageFile).list())
        store.clearActiveViewedConversation(bot.conversationId)
        store.recordIncomingReply(bot.conversationId, "First draft", messageId = "first")
        assertEquals(before, store.bots.value)
        val editor = store.create("Editor", "Edit drafts")
        assertEquals("Author", store.update(bot.id, name = "Author")?.name)
        assertNotNull(store.delete(bot.id))
        assertEquals(listOf(editor), SpecialistBotStore(storageFile).list())
    }

    @Test
    fun `failed reply and read writes can be retried`() {
        val store = SpecialistBotStore(storageFile)
        val bot = store.create("Writer", "Write drafts")
        val first = store.recordIncomingReply(bot.conversationId, "First draft", 10, "first")!!

        withBlockedReplacement {
            assertNull(store.recordIncomingReply(bot.conversationId, "Second draft", 20, "second"))
            assertFalse(store.markRead(bot.id))
            store.setActiveViewedConversation(bot.conversationId)
            assertEquals(first, store.findById(bot.id))
        }

        assertEquals(first, SpecialistBotStore(storageFile).findById(bot.id))
        store.clearActiveViewedConversation(bot.conversationId)
        val retry = store.recordIncomingReply(bot.conversationId, "Second draft", 20, "second")!!
        assertEquals(2, retry.unreadCount)
        assertEquals("Second draft", retry.lastMessagePreview)
        assertEquals(retry, store.recordIncomingReply(bot.conversationId, "Second draft", 30, "second"))
        assertTrue(store.markReadByConversationId(bot.conversationId))
        assertEquals(0, SpecialistBotStore(storageFile).findById(bot.id)!!.unreadCount)
    }

    @Test
    fun `late duplicates and out of order replies preserve the newest preview`() {
        val store = SpecialistBotStore(storageFile)
        val bot = store.create("Writer", "Write drafts")
        store.recordIncomingReply(bot.conversationId, "First", 10, "first")
        val latest = store.recordIncomingReply(bot.conversationId, "Latest", 30, "latest")!!

        assertEquals(latest, store.recordIncomingReply(bot.conversationId, "First", 40, "first"))
        val delayed = store.recordIncomingReply(bot.conversationId, "Older", 20, "older")!!
        assertEquals(3, delayed.unreadCount)
        assertEquals("Latest", delayed.lastMessagePreview)
        assertEquals(30L, delayed.lastMessageAtMs)

        store.setActiveViewedConversation(bot.conversationId)
        val viewed = store.recordIncomingReply(bot.conversationId, "Seen", 25, "seen")!!
        store.clearActiveViewedConversation(bot.conversationId)
        assertEquals(viewed, store.recordIncomingReply(bot.conversationId, "Seen", 50, "seen"))
        assertEquals(0, viewed.unreadCount)
        assertEquals(viewed, SpecialistBotStore(storageFile).findById(bot.id))
    }

    @Test
    fun `tracks unread count and preview when backgrounded and clears when viewed`() {
        val store = SpecialistBotStore(storageFile = storageFile, clock = { nowMs })
        val botA = store.create(name = "管钱助手", instructions = "管账", avatarEmoji = "💰")
        val botB = store.create(name = "英语陪练", instructions = "练口语", avatarEmoji = "📚")

        // User is currently viewing main conversation (not botA).
        store.setActiveViewedConversation("00000000-0000-0000-0000-000000000001")

        nowMs += 1_000L
        store.recordIncomingReply(
            conversationId = botA.conversationId,
            preview = "本月餐饮支出 1,420 元，比上月少 12%。",
            messageId = "msg-1",
        )
        // Duplicate delivery of the same messageId must not double-count unread.
        store.recordIncomingReply(
            conversationId = botA.conversationId,
            preview = "本月餐饮支出 1,420 元，比上月少 12%。",
            messageId = "msg-1",
        )
        assertEquals(1, store.findById(botA.id)!!.unreadCount)
        assertEquals("本月餐饮支出 1,420 元，比上月少 12%。", store.findById(botA.id)!!.lastMessagePreview)
        assertTrue(store.hasUnreadExcluding("00000000-0000-0000-0000-000000000001"))
        assertTrue(store.hasUnreadExcluding(botB.conversationId))
        assertFalse(store.hasUnreadExcluding(botA.conversationId))

        // Persist and reload keeps unreadCount & lastMessagePreview.
        val reloaded = SpecialistBotStore(storageFile = storageFile, clock = { nowMs })
        assertEquals(1, reloaded.findById(botA.id)!!.unreadCount)

        // Switching into botA clears unread immediately; new replies while viewing stay at 0 unread.
        reloaded.setActiveViewedConversation(botA.conversationId)
        assertEquals(0, reloaded.findById(botA.id)!!.unreadCount)
        nowMs += 2_000L
        reloaded.recordIncomingReply(
            conversationId = botA.conversationId,
            preview = "已为你记下一笔 38 元午餐。",
            messageId = "msg-2",
        )
        assertEquals(0, reloaded.findById(botA.id)!!.unreadCount)
        assertEquals("已为你记下一笔 38 元午餐。", reloaded.findById(botA.id)!!.lastMessagePreview)
    }

    @Test
    fun `specialist bot system prompt carries dedicated instructions decoupled from main persona`() {
        val store = SpecialistBotStore(storageFile = null)
        val bot = store.create(
            name = "管钱助手",
            instructions = "每次记账后汇报本月剩余预算。",
            avatarEmoji = "💰",
            tagline = "账单管家",
        )
        val prompt = buildSpecialistBotSystemPrompt(bot, mainPersonaName = "赵匡胤")
        assertTrue(prompt.contains("管钱助手"))
        assertTrue(prompt.contains("💰"))
        assertTrue(prompt.contains("账单管家"))
        assertTrue(prompt.contains("每次记账后汇报本月剩余预算。"))
        assertTrue(prompt.contains("赵匡胤"))
        assertTrue(prompt.contains("bot_send_message"))
    }

    @Test
    fun `async coalesced persistence updates memory immediately and flushes final state to disk`() = kotlinx.coroutines.runBlocking {
        val store = SpecialistBotStore(storageFile = storageFile, clock = { nowMs }, asyncPersist = true)
        val botA = store.create(name = "写作助手", instructions = "润色文章")
        val botB = store.create(name = "财务助手", instructions = "整理账单")
        store.recordIncomingReply(botA.conversationId, "初稿好了", timestampMs = nowMs + 10L, messageId = "m1")
        store.update(botB.id, tagline = "月度对账")

        assertEquals(2, store.list().size)
        assertEquals(1, store.findById(botA.id)!!.unreadCount)
        assertEquals("月度对账", store.findById(botB.id)!!.tagline)

        store.awaitFlushed()
        val reloaded = SpecialistBotStore(storageFile = storageFile, clock = { nowMs })
        assertEquals(2, reloaded.list().size)
        assertEquals(1, reloaded.findById(botA.id)!!.unreadCount)
        assertEquals("月度对账", reloaded.findById(botB.id)!!.tagline)
    }
}
