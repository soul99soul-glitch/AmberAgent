package app.amber.feature.todo

import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.macgateway.CloudTaskSession
import app.amber.feature.ui.components.ai.SubAgentDockRunKey
import app.amber.feature.ui.components.ai.SubAgentDockStatus
import app.amber.feature.ui.components.ai.SubAgentDockTask
import app.amber.feature.ui.pages.personalagent.buildTaskInboxProjection
import app.amber.feature.ui.pages.personalagent.computeTaskInboxBadgeCount
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalTodoStoreTest {

    @Test
    fun archivedEchoRetainsCompletedKindAndTimeUntilReopened() {
        val store = PersonalTodoStore()
        val done = store.add("done", kind = PersonalTodoKind.DONE)
        store.update(done.id, archived = true)
        val row = store.findById(done.id)!!
        store.applyRemoteUpsertFromSync(done.id, row.title, "", false, row.updatedAtMs, archived = true)
        assertEquals(row, store.findById(done.id))
        store.applyRemoteUpsertFromSync(done.id, row.title, "", false, row.updatedAtMs + 1)
        assertFalse(store.findById(done.id)!!.isDoneBucket)
    }

    @Test
    fun atomicPersistenceRestoresTodosSuggestionsRecapAndExternalOverridesAcrossRestart() {
        val dir = Files.createTempDirectory("personal-todo-store-test").toFile()
        try {
            val file = File(dir, PersonalTodoStore.FILE_NAME)
            var now = 1_000L
            val store = PersonalTodoStore(storageFile = file, clock = { now })

            val todo = store.add(title = "整理周报", note = "汇总本周三项进展")
            now = 2_000L
            val suggestion = store.add(
                title = "补录上周差旅发票",
                note = "上次聊到还没提交报销",
                kind = PersonalTodoKind.SUGGESTED,
            )
            now = 3_000L
            val done = store.add(
                title = "核对 GTA VI 发售时间",
                kind = PersonalTodoKind.DONE,
                resultSummary = "已确认官方发售日为 2026-11-19",
            )
            store.togglePinned(todo.id)
            store.toggleExternalPinned("cloud:w-pin")
            store.setExternalCompleted("cloud:w-done", true)
            store.dismissExternal("cloud:w-failed")

            val reloaded = PersonalTodoStore(storageFile = file, clock = { now })
            val state = reloaded.state.value
            assertEquals(3, state.items.size)
            assertTrue(reloaded.findById(todo.id)!!.pinned)
            assertEquals(PersonalTodoKind.SUGGESTED, reloaded.findById(suggestion.id)!!.kind)
            assertTrue(reloaded.findById(done.id)!!.isDoneBucket)
            assertEquals("已确认官方发售日为 2026-11-19", reloaded.findById(done.id)!!.resultSummary)
            assertTrue("cloud:w-pin" in state.pinnedExternalIds)
            assertTrue("cloud:w-done" in state.completedExternalIds)
            assertTrue("cloud:w-failed" in state.dismissedExternalIds)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun projectionSortsPinnedFirstFiltersPlaceholdersAndDeductsDismissedOrCompletedExternalFromBadge() {
        val dir = Files.createTempDirectory("personal-todo-projection-test").toFile()
        try {
            val file = File(dir, PersonalTodoStore.FILE_NAME)
            var now = 10_000L
            val store = PersonalTodoStore(storageFile = file, clock = { now })
            val botStore = SpecialistBotStore(storageFile = null)
            val budgetBot = botStore.create(name = "管钱助手", instructions = "记账")
            val mainConvId = Uuid.random().toString()

            val firstTodo = store.add(title = "跟进租房合同", conversationId = mainConvId)
            now = 20_000L
            val secondTodo = store.add(title = "核对本月餐饮开销", conversationId = budgetBot.conversationId)
            now = 25_000L
            store.togglePinned(firstTodo.id)

            val failedCloud = CloudTaskSession(
                workItemId = "w-fail-1",
                topicId = "t1",
                conversationId = mainConvId,
                title = "帮我搜搜 gta 发售时间",
                progressText = "执行异常: Socket timeout has expired [url=https://api.deepseek.com/v1]",
                active = false,
                outcome = "failed",
                updatedAtMs = 30_000L,
            )
            val blockedCloud = CloudTaskSession(
                workItemId = "w-block-1",
                topicId = "t2",
                conversationId = mainConvId,
                title = "核实历代五作发售日",
                active = false,
                outcome = "blocked",
                updatedAtMs = 28_000L,
            )
            val placeholderLocal = CloudTaskSession(
                workItemId = "w-placeholder",
                topicId = "t3",
                conversationId = mainConvId,
                title = "生成回复",
                active = true,
                updatedAtMs = 31_000L,
            )
            val blankMac = CloudTaskSession(
                workItemId = "w-blank",
                topicId = "t4",
                conversationId = mainConvId,
                title = "   ",
                active = true,
                updatedAtMs = 32_000L,
            )
            val failedSubAgent = SubAgentDockTask(
                key = SubAgentDockRunKey(taskId = "sub-1", createdAtMs = 500L),
                title = "抓取财报要点",
                sourceConversationId = Uuid.parse(budgetBot.conversationId),
                status = SubAgentDockStatus.FAILED,
                startedAtMs = 500L,
                finishedAtMs = 15_000L,
            )

            val initial = buildTaskInboxProjection(
                todoState = store.state.value,
                cloudTasks = listOf(failedCloud, blockedCloud),
                macTasks = listOf(blankMac),
                localTasks = listOf(placeholderLocal),
                subAgentTasks = listOf(failedSubAgent),
                mainConversationId = mainConvId,
                specialistBots = botStore.list(),
            )

            // Placeholder "生成回复" and blank titles are excluded; 3 real external attention items drive the badge.
            assertEquals(3, initial.badgeCount)
            assertEquals(5, initial.activeItems.size)
            // Pinned personal todo stays first despite older timestamp.
            assertEquals("todo:${firstTodo.id}", initial.activeItems.first().id)
            // Specialist bot conversationId resolves to readable bot name, never UUID.
            val botTodoEntry = initial.activeItems.first { it.id == "todo:${secondTodo.id}" }
            assertEquals("管钱助手", botTodoEntry.sourceLabel)
            // Failed external task never leaks raw Socket timeout / URLs.
            val failedEntry = initial.activeItems.first { it.id == "cloud:w-fail-1" }
            assertFalse(failedEntry.subtitle.orEmpty().contains("Socket timeout", ignoreCase = true))
            assertFalse(failedEntry.subtitle.orEmpty().contains("https://"))
            assertTrue(failedEntry.subtitle.orEmpty().contains("左滑清理"))

            // Dismissing one failed item and checking off the other two immediately drops badge to 0.
            store.dismissExternal("cloud:w-fail-1")
            store.setExternalCompleted("cloud:w-block-1", true)
            store.dismissExternal(PersonalTodoStore.subAgentExternalId("sub-1", 500L))

            val reloaded = PersonalTodoStore(storageFile = file, clock = { now })
            val afterReloadCount = computeTaskInboxBadgeCount(
                todoState = reloaded.state.value,
                cloudTasks = listOf(failedCloud, blockedCloud),
                macTasks = listOf(blankMac),
                localTasks = listOf(placeholderLocal),
                subAgentTasks = listOf(failedSubAgent),
            )
            assertEquals(0, afterReloadCount)

            val afterReloadProjection = buildTaskInboxProjection(
                todoState = reloaded.state.value,
                cloudTasks = listOf(failedCloud, blockedCloud),
                macTasks = listOf(blankMac),
                localTasks = listOf(placeholderLocal),
                subAgentTasks = listOf(failedSubAgent),
                mainConversationId = mainConvId,
                specialistBots = botStore.list(),
            )
            assertTrue(afterReloadProjection.activeItems.none { it.id == "cloud:w-fail-1" })
            assertTrue(afterReloadProjection.recentDoneItems.any { it.id == "cloud:w-block-1" })

            // Clear completed dismisses completed external items as well.
            reloaded.clearCompleted(afterReloadProjection.completedExternalIdsInView)
            val afterClear = buildTaskInboxProjection(
                todoState = reloaded.state.value,
                cloudTasks = listOf(failedCloud, blockedCloud),
                macTasks = emptyList(),
                localTasks = emptyList(),
                subAgentTasks = emptyList(),
                mainConversationId = mainConvId,
            )
            assertTrue(afterClear.recentDoneItems.isEmpty())
            assertEquals(0, afterClear.badgeCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun adoptSuggestionMovesItToTodoAndAttachesConversation() {
        val store = PersonalTodoStore(storageFile = null)
        val mainConvId = Uuid.random().toString()
        val suggestion = store.add(
            title = "整理下周旅行清单",
            note = "之前提到去京都还没列证件清单",
            kind = PersonalTodoKind.SUGGESTED,
        )
        assertEquals(PersonalTodoKind.SUGGESTED, suggestion.kind)

        val adopted = store.adoptAndAttachConversation(suggestion.id, mainConvId, "主对话")!!
        assertEquals(PersonalTodoKind.TODO, adopted.kind)
        assertFalse(adopted.isDoneBucket)
        assertEquals(mainConvId, adopted.conversationId)
        assertEquals("主对话", adopted.sourceLabel)
    }

    @Test
    fun asyncCoalescedPersistencePreservesFinalStateAndHandlesCorruptJson() = kotlinx.coroutines.runBlocking {
        val dir = Files.createTempDirectory("personal-todo-async-test").toFile()
        try {
            val file = File(dir, PersonalTodoStore.FILE_NAME)
            file.writeText("{corrupt-json")
            val corruptStore = PersonalTodoStore(storageFile = file, asyncPersist = true)
            assertTrue(corruptStore.list().isEmpty())

            val ids = (1..20).map { idx ->
                corruptStore.add(title = "异步待办 #$idx").id
            }
            corruptStore.togglePinned(ids.last())
            corruptStore.setCompleted(ids.first(), true, resultSummary = "已完成")
            // Memory state is updated optimistically before flush completes.
            assertEquals(20, corruptStore.list().size)
            assertTrue(corruptStore.findById(ids.last())!!.pinned)

            corruptStore.awaitFlushed()
            val reloaded = PersonalTodoStore(storageFile = file)
            assertEquals(20, reloaded.list().size)
            assertTrue(reloaded.findById(ids.last())!!.pinned)
            assertTrue(reloaded.findById(ids.first())!!.completed)
            assertEquals("已完成", reloaded.findById(ids.first())!!.resultSummary)
        } finally {
            dir.deleteRecursively()
        }
    }
}
