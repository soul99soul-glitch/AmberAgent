package app.amber.feature.notes

import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.MainAgentToolProfile
import app.amber.core.service.describeToolActivityNaturally
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.macgateway.ProactiveEventMeta
import app.amber.feature.tools.TOOL_SEARCH_TOOL_NAME
import app.amber.feature.tools.ToolExposureState
import app.amber.feature.tools.ToolProfileFilter
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.tools.ToolRisk
import app.amber.feature.ui.pages.personalagent.buildNotesWallProjection
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentNotesStoreTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun atomicPersistencePinSortingAndArchiveNeverResurrectAcrossRestart() {
        val dir = Files.createTempDirectory("agent-notes-store-test").toFile()
        try {
            val file = File(dir, AgentNotesStore.FILE_NAME)
            var now = 1_000L
            val store = AgentNotesStore(storageFile = file, clock = { now })

            val first = store.add(
                id = "cron:task1:run1",
                title = "早报简讯",
                body = "今天天气晴朗，上午 10 点有周会。",
                authorName = "日程助理",
                authorBotId = "bot-1",
                authorAvatarEmoji = "📅",
                isMainPersona = false,
                sourceKind = AgentNoteSourceKind.CRON,
            )
            now = 2_000L
            val second = store.add(
                id = "heartbeat:hb1",
                title = "发现一条待回复消息",
                body = "昨天的设计评审纪要还没确认收尾。",
                authorName = "Amber",
                isMainPersona = true,
                sourceKind = AgentNoteSourceKind.HEARTBEAT,
            )

            // Pinning the older note moves it to the top.
            assertTrue(store.togglePinned(first.id))
            assertEquals(listOf(first.id, second.id), store.listActive().map { it.id })
            assertEquals(2, store.unreadCount())

            // Archiving removes from active list, marks read, and persists against duplicate retries.
            assertTrue(store.archive(second.id))
            assertEquals(listOf(first.id), store.listActive().map { it.id })
            assertEquals(1, store.unreadCount())

            // Cloud card archive/pin/read overrides persist too.
            store.archiveCloudCard("sig-archived")
            store.toggleCloudCardPinned("sig-pinned")
            store.markCloudCardRead("sig-read")

            // Reload from disk.
            val reloaded = AgentNotesStore(storageFile = file, clock = { now })
            assertEquals(listOf(first.id), reloaded.listActive().map { it.id })
            assertTrue(reloaded.findById(first.id)!!.pinned)
            assertTrue(reloaded.findById(second.id)!!.archived)
            assertTrue("sig-archived" in reloaded.state.value.archivedCloudSignalIds)
            assertTrue("sig-pinned" in reloaded.state.value.pinnedCloudSignalIds)
            assertTrue("sig-read" in reloaded.state.value.readCloudSignalIds)

            // Idempotent re-add with the same explicit WorkManager key never resurrects an archived note.
            val retryResult = reloaded.add(
                id = "heartbeat:hb1",
                title = "发现一条待回复消息",
                body = "重试写入",
                authorName = "Amber",
                sourceKind = AgentNoteSourceKind.HEARTBEAT,
            )
            assertTrue(retryResult.archived)
            assertEquals(listOf(first.id), reloaded.listActive().map { it.id })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun leaveNoteToolIsResidentApprovalFreeAndPostsToNotesWall() = runBlocking {
        val store = AgentNotesStore(storageFile = null)
        val convId = Uuid.random()
        val tool = createLeaveNoteTool(
            notesStore = store,
            conversationId = convId,
            authorDescriptorProvider = {
                NoteAuthorDescriptor(
                    botId = "bot-budget",
                    name = "管钱助手",
                    avatarEmoji = "💰",
                    isMainPersona = false,
                )
            },
        )

        // Resident in MINIMAL profile, Normal risk, approval-free, exposed in lazy mode, natural Chinese phrase.
        assertEquals(
            setOf(LEAVE_NOTE_TOOL_NAME),
            ToolProfileFilter.filter(listOf(tool), MainAgentToolProfile.MINIMAL).tools.map { it.name }.toSet(),
        )
        val meta = ToolRegistry.from(listOf(tool)).metadataFor(LEAVE_NOTE_TOOL_NAME)!!
        assertFalse(meta.mutates)
        assertFalse(meta.needsApproval)
        assertTrue(meta.autoApprovable)
        assertEquals(ToolRisk.Normal, meta.risk)

        val hidden = (0 until 45).map { idx ->
            Tool(name = "hidden_$idx", description = "hidden $idx", execute = { listOf(UIMessagePart.Text("ok")) })
        }
        val search = Tool(name = TOOL_SEARCH_TOOL_NAME, description = "search", execute = { emptyList() })
        val exposure = ToolExposureState.from(hidden + tool + search)
        assertTrue(LEAVE_NOTE_TOOL_NAME in exposure.toolsForStep().map { it.name })
        assertEquals("正在给你留便签", describeToolActivityNaturally(LEAVE_NOTE_TOOL_NAME))

        val rawResult = tool.execute(
            buildJsonObject {
                put("title", "本月餐饮预算提醒")
                put("body", "目前餐饮支出已达预算的 82%，周末聚餐前可以留意下余额。")
            },
        )
        val payload = json.parseToJsonElement((rawResult.single() as UIMessagePart.Text).text).jsonObject
        assertTrue(payload["ok"]!!.jsonPrimitive.boolean)
        assertEquals("posted", payload["status"]!!.jsonPrimitive.content)

        val active = store.listActive()
        assertEquals(1, active.size)
        assertEquals("管钱助手", active.single().authorName)
        assertEquals("💰", active.single().authorAvatarEmoji)
        assertFalse(active.single().isMainPersona)
        assertEquals(AgentNoteSourceKind.BOT_NOTE, active.single().sourceKind)
        assertEquals(convId.toString(), active.single().conversationId)
    }

    @Test
    fun projectionCombinesNotesAndCloudProactiveCardsAndExcludesArchivedOnes() {
        val store = AgentNotesStore(storageFile = null, clock = { 20_000L })
        store.add(
            title = "早报简讯",
            body = "今日三条重点进展已整理。",
            authorName = "Amber",
            sourceKind = AgentNoteSourceKind.CRON,
        )
        store.archiveCloudCard("sig-hidden")

        val visibleCloud = ProactiveCard(
            gatewayId = "gw",
            deviceId = "dev",
            eventId = "ev-1",
            signalId = "sig-visible",
            seq = 1L,
            text = "云端巡检发现你的项目有 1 个新 Release。",
            meta = ProactiveEventMeta(
                signalId = "sig-visible",
                topicKey = "release:amber",
                category = "monitor",
                title = "新版本发布提醒",
            ),
            receivedAt = 30_000L,
        )
        val hiddenCloud = visibleCloud.copy(
            eventId = "ev-2",
            signalId = "sig-hidden",
            meta = ProactiveEventMeta(
                signalId = "sig-hidden",
                topicKey = "release:old",
                category = "monitor",
                title = "已归档提醒",
            ),
        )

        val projection = buildNotesWallProjection(
            notesState = store.state.value,
            cloudCards = listOf(visibleCloud, hiddenCloud),
            mainPersonaName = "小琥珀",
        )
        assertNotNull(projection.focusNote)
        assertEquals("cloud:sig-visible", projection.focusNote!!.id)
        assertEquals(1, projection.gridNotes.size)
        assertEquals("早报简讯", projection.gridNotes.single().title)
        assertEquals(2, projection.unreadCount)
    }

    @Test
    fun asyncCoalescedPersistencePreservesOrderAndFinalStateOnDisk() = runBlocking {
        val dir = Files.createTempDirectory("agent-notes-async-test").toFile()
        try {
            val file = File(dir, AgentNotesStore.FILE_NAME)
            var now = 1_000L
            val store = AgentNotesStore(storageFile = file, clock = { ++now }, asyncPersist = true)
            val created = (1..15).map { idx ->
                store.add(title = "便签 $idx", body = "正文 $idx", authorName = "Amber")
            }
            store.togglePinned(created.first().id)
            store.archive(created.last().id)
            assertEquals(14, store.listActive().size)

            store.awaitFlushed()
            val reloaded = AgentNotesStore(storageFile = file)
            assertEquals(14, reloaded.listActive().size)
            assertTrue(reloaded.findById(created.first().id)!!.pinned)
            assertTrue(reloaded.findById(created.last().id)!!.archived)
        } finally {
            dir.deleteRecursively()
        }
    }
}
