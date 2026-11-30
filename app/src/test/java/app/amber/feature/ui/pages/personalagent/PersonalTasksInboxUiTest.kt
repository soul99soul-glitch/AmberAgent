package app.amber.feature.ui.pages.personalagent

import android.app.Application
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import app.amber.feature.macgateway.CloudTaskSession
import app.amber.feature.todo.PersonalTodoItem
import app.amber.feature.todo.PersonalTodoKind
import app.amber.feature.todo.PersonalTodoStore
import app.amber.feature.ui.components.ai.SubAgentDockRunKey
import app.amber.feature.ui.components.ai.SubAgentDockStatus
import app.amber.feature.ui.components.ai.SubAgentDockTask
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class PersonalTasksInboxUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun rendersThreeSectionsWithZeroEngineeringLeakageAndSupportsGesturesAndDelegation() {
        var now = 100_000L
        val store = PersonalTodoStore(storageFile = null, clock = { now })
        val mainConvId = Uuid.random().toString()
        val activeTodo = store.add(title = "准备明早产品评审", conversationId = mainConvId, sourceLabel = "主对话")
        now = 110_000L
        val suggested = store.add(
            title = "把刚才的会议纪要同步到飞书",
            note = "你刚总结完要点还没同步出去",
            kind = PersonalTodoKind.SUGGESTED,
        )
        now = 120_000L
        store.add(
            title = "核实 GTA VI 发售日",
            kind = PersonalTodoKind.DONE,
            resultSummary = "已确认 2026-11-19 官方发售",
            conversationId = mainConvId,
            sourceLabel = "主对话",
        )

        val noisyCloudTasks = listOf(
            CloudTaskSession(
                workItemId = "w-fail-ui",
                topicId = "t1",
                conversationId = mainConvId,
                title = "查航班退改政策",
                progressText = "Socket timeout has expired [url=https://api.example.com] generation · completed · terminal · 可取消: no",
                active = false,
                outcome = "failed",
                updatedAtMs = 130_000L,
            ),
            CloudTaskSession(
                workItemId = "w-placeholder-ui",
                topicId = "t2",
                conversationId = mainConvId,
                title = "生成回复",
                active = true,
                updatedAtMs = 140_000L,
            ),
        )

        val delegated = mutableListOf<PersonalTodoItem>()
        val openedConversations = mutableListOf<String>()

        compose.setContent {
            val todoState by store.state.collectAsState()
            val projection = buildTaskInboxProjection(
                todoState = todoState,
                cloudTasks = noisyCloudTasks,
                macTasks = emptyList(),
                localTasks = emptyList(),
                subAgentTasks = emptyList(),
                mainConversationId = mainConvId,
            )
            PersonalTasksInboxContent(
                projection = projection,
                onToggleComplete = { entry ->
                    if (entry.isExternal) store.toggleExternalCompleted(entry.rawId) else store.toggleCompleted(entry.rawId)
                },
                onTogglePin = { entry ->
                    if (entry.isExternal) store.toggleExternalPinned(entry.rawId) else store.togglePinned(entry.rawId)
                },
                onDelete = { entry ->
                    if (entry.isExternal) store.dismissExternal(entry.rawId) else store.delete(entry.rawId)
                },
                onOpenConversation = { openedConversations += it },
                onDelegateSuggestion = { delegated += it },
                onClearCompleted = { store.clearCompleted(projection.completedExternalIdsInView) },
                nowMs = 150_000L,
            )
        }

        // All 3 sections appear cleanly.
        compose.onNodeWithTag("tasks-section-active").assertIsDisplayed()
        compose.onNodeWithTag("tasks-section-suggested").assertIsDisplayed()
        compose.onNodeWithTag("tasks-section-recap").assertIsDisplayed()
        compose.onNodeWithText("准备明早产品评审").assertIsDisplayed()
        compose.onNodeWithText("查航班退改政策").assertIsDisplayed()
        compose.onNodeWithText("把刚才的会议纪要同步到飞书").assertIsDisplayed()
        compose.onNodeWithText("核实 GTA VI 发售日").assertIsDisplayed()

        // Zero internal/engineering leakage in the rendered UI.
        compose.onNodeWithText("生成回复", substring = true).assertDoesNotExist()
        compose.onNodeWithText("generation", substring = true, ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("可取消", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Socket timeout", substring = true, ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText(mainConvId, substring = true).assertDoesNotExist()

        // Swipe right on active todo pins it.
        compose.onNodeWithTag("todo-row-todo:${activeTodo.id}").performTouchInput { swipeRight() }
        compose.waitForIdle()
        compose.onNodeWithTag("todo-pin-badge-todo:${activeTodo.id}", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(store.findById(activeTodo.id)!!.pinned)

        // Swipe left on residual failed external task dismisses it immediately and persists dismissal.
        compose.onNodeWithTag("todo-row-cloud:w-fail-ui").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithText("查航班退改政策").assertDoesNotExist()
        assertTrue("cloud:w-fail-ui" in store.state.value.dismissedExternalIds)

        // Tap "交给 Amber" on suggested card triggers delegation callback.
        compose.onNodeWithTag("todo-delegate-todo:${suggested.id}").performClick()
        compose.waitForIdle()
        assertEquals(listOf(suggested.id), delegated.map { it.id })

        // Tapping a conversation-linked item opens its conversation.
        compose.onNodeWithTag("todo-row-todo:${activeTodo.id}").performClick()
        assertEquals(listOf(mainConvId), openedConversations)
    }

    @Test
    fun emptySectionsHideAutomaticallyAndRecapClearCompletedCleansDoneBucket() {
        val store = PersonalTodoStore(storageFile = null)
        store.add(title = "已完成的调研", kind = PersonalTodoKind.DONE, resultSummary = "已输出结论")

        compose.setContent {
            val todoState by store.state.collectAsState()
            val projection = buildTaskInboxProjection(
                todoState = todoState,
                cloudTasks = emptyList(),
                macTasks = emptyList(),
                localTasks = emptyList(),
                subAgentTasks = emptyList(),
            )
            PersonalTasksInboxContent(
                projection = projection,
                onToggleComplete = { store.toggleCompleted(it.rawId) },
                onTogglePin = { store.togglePinned(it.rawId) },
                onDelete = { store.delete(it.rawId) },
                onOpenConversation = {},
                onDelegateSuggestion = {},
                onClearCompleted = { store.clearCompleted(projection.completedExternalIdsInView) },
            )
        }

        // Empty active & suggested sections do not render at all.
        compose.onNodeWithTag("tasks-section-active").assertDoesNotExist()
        compose.onNodeWithTag("tasks-section-suggested").assertDoesNotExist()
        compose.onNodeWithTag("tasks-section-recap").assertIsDisplayed()

        // Clearing completed transitions cleanly to the empty state.
        compose.onNodeWithTag("tasks-clear-completed").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("personal-tasks-empty").assertIsDisplayed()
    }

    @Test
    fun computeTaskInboxBadgeCountFastPathMatchesProjectionAcrossAllStatesAndSuppressesProgressChurn() {
        val store = PersonalTodoStore(storageFile = null, clock = { 100_000L })
        val convId = Uuid.random().toString()
        store.add(title = "普通待办不影响角标", kind = PersonalTodoKind.TODO, conversationId = convId)
        store.add(title = "建议也不影响角标", kind = PersonalTodoKind.SUGGESTED, conversationId = convId)
        store.add(title = "已完成也不影响角标", kind = PersonalTodoKind.DONE, conversationId = convId)
        store.dismissExternal(PersonalTodoStore.cloudExternalId("c-dismissed"))
        store.toggleExternalCompleted(PersonalTodoStore.macExternalId("m-user-done"))
        store.dismissExternal(PersonalTodoStore.subAgentExternalId("sa-dismissed", 10L))
        store.toggleExternalCompleted(PersonalTodoStore.subAgentExternalId("sa-user-done", 11L))

        val cloudTasks = listOf(
            CloudTaskSession(workItemId = "c-run", topicId = "t", conversationId = convId, title = "云端运行中", active = true, progressText = "step 1", updatedAtMs = 1L),
            CloudTaskSession(workItemId = "c-queued", topicId = "t", conversationId = convId, title = "云端排队中", active = false, outcome = "queued", updatedAtMs = 2L),
            CloudTaskSession(workItemId = "c-paused", topicId = "t", conversationId = convId, title = "云端已暂停", active = false, outcome = "PAUSED", updatedAtMs = 3L),
            CloudTaskSession(workItemId = "c-blocked", topicId = "t", conversationId = convId, title = "云端待确认", active = false, outcome = "blocked", updatedAtMs = 4L),
            CloudTaskSession(workItemId = "c-failed", topicId = "t", conversationId = convId, title = "云端失败", active = false, outcome = "failed", updatedAtMs = 5L),
            CloudTaskSession(workItemId = "c-interrupted", topicId = "t", conversationId = convId, title = "云端中断", active = false, outcome = "interrupted", updatedAtMs = 6L),
            CloudTaskSession(workItemId = "c-unknown", topicId = "t", conversationId = convId, title = "结果未知", active = false, outcome = "completed", outcomeUnknown = true, outcomeUnknownAbandoned = false, updatedAtMs = 7L),
            CloudTaskSession(workItemId = "c-unknown-abandoned", topicId = "t", conversationId = convId, title = "结果未知已放弃", active = false, outcome = "completed", outcomeUnknown = true, outcomeUnknownAbandoned = true, updatedAtMs = 8L),
            CloudTaskSession(workItemId = "c-done", topicId = "t", conversationId = convId, title = "云端已完成", active = false, outcome = "completed", updatedAtMs = 9L),
            CloudTaskSession(workItemId = "c-cancelled", topicId = "t", conversationId = convId, title = "云端已取消", active = false, outcome = "cancelled", updatedAtMs = 10L),
            CloudTaskSession(workItemId = "c-dismissed", topicId = "t", conversationId = convId, title = "已忽略失败任务", active = false, outcome = "failed", updatedAtMs = 11L),
            CloudTaskSession(workItemId = "c-placeholder", topicId = "t", conversationId = convId, title = "生成回复", active = true, updatedAtMs = 12L),
            CloudTaskSession(workItemId = "c-uuid-title", topicId = "t", conversationId = convId, title = convId, active = true, updatedAtMs = 13L),
        )
        val macTasks = listOf(
            CloudTaskSession(workItemId = "m-active", topicId = "t", conversationId = convId, title = "Mac 编译", active = true, updatedAtMs = 20L),
            CloudTaskSession(workItemId = "m-user-done", topicId = "t", conversationId = convId, title = "Mac 手动勾选完成", active = false, outcome = "failed", updatedAtMs = 21L),
        )
        val localTasks = listOf(
            CloudTaskSession(workItemId = "l-running", topicId = "t", conversationId = convId, title = "本地异步任务", active = true, progressText = "正在抓取网页 1/3", updatedAtMs = 30L),
            CloudTaskSession(workItemId = "l-done", topicId = "t", conversationId = convId, title = "本地已完成", active = false, outcome = "completed", updatedAtMs = 31L),
        )
        val subAgentTasks = listOf(
            SubAgentDockTask(key = SubAgentDockRunKey("sa-run", 1L), title = "子代理检索", sourceConversationId = null, status = SubAgentDockStatus.RUNNING, startedAtMs = 1L),
            SubAgentDockTask(key = SubAgentDockRunKey("sa-wait", 2L), title = "子代理等审批", sourceConversationId = null, status = SubAgentDockStatus.APPROVAL_REQUIRED, startedAtMs = 2L),
            SubAgentDockTask(key = SubAgentDockRunKey("sa-fail", 3L), title = "子代理失败", sourceConversationId = null, status = SubAgentDockStatus.FAILED, startedAtMs = 3L),
            SubAgentDockTask(key = SubAgentDockRunKey("sa-timeout", 4L), title = "子代理超时", sourceConversationId = null, status = SubAgentDockStatus.TIMED_OUT, startedAtMs = 4L),
            SubAgentDockTask(key = SubAgentDockRunKey("sa-int", 5L), title = "子代理中断", sourceConversationId = null, status = SubAgentDockStatus.INTERRUPTED, startedAtMs = 5L),
            SubAgentDockTask(key = SubAgentDockRunKey("sa-done", 6L), title = "子代理完成", sourceConversationId = null, status = SubAgentDockStatus.COMPLETED, startedAtMs = 6L),
            SubAgentDockTask(key = SubAgentDockRunKey("sa-cancel", 7L), title = "子代理取消", sourceConversationId = null, status = SubAgentDockStatus.CANCELLED, startedAtMs = 7L),
            SubAgentDockTask(key = SubAgentDockRunKey("sa-dismissed", 10L), title = "子代理已忽略", sourceConversationId = null, status = SubAgentDockStatus.FAILED, startedAtMs = 10L),
            SubAgentDockTask(key = SubAgentDockRunKey("sa-user-done", 11L), title = "子代理手动完成", sourceConversationId = null, status = SubAgentDockStatus.FAILED, startedAtMs = 11L),
            SubAgentDockTask(key = SubAgentDockRunKey("sa-placeholder", 12L), title = "work_abc12345", sourceConversationId = null, status = SubAgentDockStatus.RUNNING, startedAtMs = 12L),
        )

        val todoState = store.state.value
        val projection = buildTaskInboxProjection(
            todoState = todoState,
            cloudTasks = cloudTasks,
            macTasks = macTasks,
            localTasks = localTasks,
            subAgentTasks = subAgentTasks,
            mainConversationId = convId,
        )
        val fastCount = computeTaskInboxBadgeCount(
            todoState = todoState,
            cloudTasks = cloudTasks,
            macTasks = macTasks,
            localTasks = localTasks,
            subAgentTasks = subAgentTasks,
        )
        val keyCount = computeTaskInboxBadgeCountFromKeys(
            todoMask = TaskBadgeTodoMask(todoState.dismissedExternalIds, todoState.completedExternalIds),
            cloudTasks = cloudTasks.map { it.toTaskBadgeKey() },
            macTasks = macTasks.map { it.toTaskBadgeKey() },
            localTasks = localTasks.map { it.toTaskBadgeKey() },
            subAgentTasks = subAgentTasks.map { it.toTaskBadgeKey() },
        )

        // Expected: cloud (7: run/queued/paused/blocked/failed/interrupted/unknown) + mac (1) + local (1) + subAgent (5) = 14
        assertEquals(14, projection.badgeCount)
        assertEquals(projection.badgeCount, fastCount)
        assertEquals(projection.badgeCount, keyCount)

        // Progress text / timestamp churn does not alter TaskBadgeSessionKey so distinctUntilChanged drops it.
        val beforeChurn = localTasks.first().toTaskBadgeKey()
        val afterChurn = localTasks.first().copy(
            progressText = "正在抓取网页 2/3",
            resultText = "partial output",
            updatedAtMs = 999_999L,
        ).toTaskBadgeKey()
        assertEquals(beforeChurn, afterChurn)
        assertEquals(120_000L, alignToMinuteMs(120_000L))
        assertEquals(120_000L, alignToMinuteMs(179_999L))
    }
}
