package app.amber.feature.terminal

import app.amber.feature.runtime.AgentToolActivityStore
import app.amber.feature.runtime.SandboxActivityUiState
import app.amber.feature.runtime.ToolActivityTitleResolver
import app.amber.feature.runtime.ToolActivityStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentToolActivityStoreTest {
    @Test
    fun startToolUsesPresentationTitleResolver() {
        val store = AgentToolActivityStore(
            ToolActivityTitleResolver { toolName, _, inputPreview ->
                "$toolName: $inputPreview"
            }
        )

        store.startTool(
            toolName = "app_open",
            title = "打开应用",
            inputPreview = "{\"package_name\":\"com.example.app\"}",
        )

        assertEquals(
            "app_open: {\"package_name\":\"com.example.app\"}",
            store.sandboxActivity.value?.title,
        )
    }

    @Test
    fun explicitTerminalStatusOverridesZeroExitCode() {
        listOf(ToolActivityStatus.TIMED_OUT, ToolActivityStatus.INTERRUPTED).forEach { status ->
            val store = AgentToolActivityStore()
            store.start(
                SandboxActivityUiState(
                    toolCallId = status.name,
                    toolName = "terminal_job_start",
                    title = "Terminal job",
                    status = ToolActivityStatus.RUNNING,
                )
            )

            store.complete(status.name, exitCode = 0, output = "", explicitStatus = status)

            assertEquals(status, store.sandboxActivity.value?.status)
        }
    }

    @Test
    fun tracksExecutingToolsPerConversationWithoutLeakingAcrossScopes() = runBlocking {
        val store = AgentToolActivityStore()

        assertEquals(emptyList<String>(), store.activeExecutingToolsFlow("conv-a").first())

        store.recordToolExecutionStarted("conv-a", "web_search")
        store.recordToolExecutionStarted("conv-a", "device_call")
        store.recordToolExecutionStarted("conv-b", "memory_search")

        assertEquals(listOf("web_search", "device_call"), store.activeExecutingToolsFlow("conv-a").first())
        assertEquals(listOf("memory_search"), store.activeExecutingToolsFlow("conv-b").first())

        store.recordToolExecutionFinished("conv-a", "device_call")
        assertEquals(listOf("web_search"), store.activeExecutingToolsFlow("conv-a").first())

        store.recordToolExecutionFinished("conv-a", "web_search")
        assertEquals(emptyList<String>(), store.activeExecutingToolsFlow("conv-a").first())
        assertEquals(listOf("memory_search"), store.activeExecutingToolsFlow("conv-b").first())

        // Blank/null scopes and mismatched finishes are safe no-ops.
        store.recordToolExecutionStarted(null, "web_search")
        store.recordToolExecutionFinished("conv-a", "non_existent")
        assertEquals(mapOf("conv-b" to listOf("memory_search")), store.executingToolsByConversation.value)
    }
}
