package app.amber.feature.bot

import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
}
