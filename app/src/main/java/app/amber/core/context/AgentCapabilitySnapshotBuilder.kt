package app.amber.core.context

import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.feature.task.AgentTaskSnapshot
import app.amber.feature.task.AgentTaskStore
import app.amber.feature.task.running
import app.amber.feature.tools.ToolRegistry

class AgentCapabilitySnapshotBuilder(
    private val agentTaskStore: AgentTaskStore? = null,
) {
    internal fun activeTasks(conversationId: String): List<AgentTaskSnapshot> =
        agentTaskStore?.tasksFlow?.value.orEmpty()
            .asSequence()
            .filter { task ->
                task.sourceConversationId == conversationId && task.type != "generation" && task.status.running
            }
            .take(8)
            .toList()

    internal fun taskContext(tasks: List<AgentTaskSnapshot>): String =
        tasks.take(8).joinToString("\n") { task ->
            val retry = if (task.retryPolicy.retryable) " · retryable" else ""
            val output = if (task.outputRef?.exists == true) " · output readable" else ""
            "- ${task.taskId} · ${task.type} · ${task.status.name.lowercase()} · ${task.recoveryState.name.lowercase()}$retry$output · ${task.title.take(80)}"
        }

    internal fun build(
        tools: List<Tool>,
        tasks: List<AgentTaskSnapshot>,
        maxChars: Int = DEFAULT_MAX_CHARS,
    ): UIMessage {
        val metadata = runCatching { ToolRegistry.from(tools).metadata }.getOrDefault(emptyList())
        val categorySummary = metadata
            .groupBy { it.category }
            .entries
            .sortedBy { it.key }
            .joinToString("\n") { (category, items) ->
                "- $category: ${items.take(12).joinToString(", ") { it.name }}${if (items.size > 12) " (+${items.size - 12})" else ""}"
            }
        val boundarySummary = metadata
            .filter { it.mutates || it.risk.name != "Normal" }
            .take(24)
            .joinToString(", ") { "${it.name}:${it.risk.name.lowercase()}" }
            .ifBlank { "No mutating or sensitive tools in this run." }
        val taskSummary = taskContext(tasks).ifBlank { "- No known background tasks." }
        val screenAutomationGuidance = if (metadata.any { it.name == "screen_run_goal" }) {
            """

            Screen automation:
            - When Jev screen automation is enabled, prefer screen_run_goal for bounded user-requested screen goals. Give it the complete browsing goal and permitted search text in one call. After approval it can navigate and scroll from fresh snapshots until completion or handback.
            - Jev is a judgment service, not a JavaScript engine. If it is disabled or unavailable, open the app with screen_open_app(display_mode=virtual) for a virtual-screen request, then use screen_read_ui, screen_screenshot and individual gestures on that same display. Finish with screen_stop. No Jev setup is needed.
            - Media & screenshot delivery: after screen_screenshot (virtual or physical) or wm_screenshot, you CAN send images/files directly into the chat timeline for the user with send_to_chat(path/paths), save images/videos to the system Gallery (Pictures/Amber) with save_to_gallery, export files to Downloads with save_to_downloads, inspect local/gallery images with view_image, run local OCR with ocr_image, or share via share_file. Never claim screenshots cannot be shown or saved.
            """.trimIndent()
        } else {
            ""
        }
        val webAutomationGuidance = if (metadata.any { it.name == "wm_run_goal" }) {
            """

            Web automation:
            - When Jev web automation is enabled, prefer wm_run_goal for bounded user-requested web goals on an existing WebMount session. It observes the live page and chooses among low-risk actions in a finite loop.
            - Jev is a judgment service, not a JavaScript engine. If it is disabled or unavailable, use the individual wm_* tools and their normal permission gates.
            """.trimIndent()
        } else {
            ""
        }
        val raw = """
            [AmberAgent capability snapshot after context compaction]
            This snapshot refreshes current runtime abilities after compact summaries. It is not a user message.

            Available tool categories:
            ${categorySummary.ifBlank { "- No tools currently available." }}

            Sensitive / mutating boundaries:
            $boundarySummary

            Skills and workflows:
            Use tool_search to expose callable schemas for hidden tools. tools_list is catalog/debug only and does not make hidden tools callable. Skills, MCP, Sub Agent, Model Council and Cron are visible only when their tools appear above.
$screenAutomationGuidance$webAutomationGuidance

            Background tasks:
            $taskSummary
        """.trimIndent()
        val text = if (raw.length <= maxChars) {
            "$raw\n\ntruncated=false"
        } else {
            raw.take(maxChars - 48) + "\n\ntruncated=true"
        }
        return UIMessage.system(text)
    }

    private companion object {
        const val DEFAULT_MAX_CHARS = 8_000
    }
}
