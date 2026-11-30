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
}
