package app.amber.feature.tools

import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.ScreenOcrEngine
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.VirtualDisplayRunNotifier
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import app.amber.core.automation.display.VirtualDisplayRunControlState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ScreenRunBinding(val runId: String?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ScreenRunBinding>
}

internal fun Tool.bindScreenRun(runId: String?) = copy(execute = { input ->
    val parts = withContext(ScreenRunBinding(runId)) { execute(input) }
    if (name == "screen_open_app" && runId != null) {
        // A parked run can be restored in a new process, after its virtual display has died.
        parts.map { part ->
            if (part is UIMessagePart.Text) part.copy(metadata = buildJsonObject {
                part.metadata?.forEach { (key, value) -> put(key, value) }
                put("screen_owner_run", runId)
                put("virtual_screen_requested", SharedScreenDisplays.expectsVirtual(runId))
            }) else part
        }
    } else parts
})

internal class SharedScreenDisplay(
    val live: ActiveVirtualDisplayRun,
    val width: Int,
    val height: Int,
    val ocr: ScreenOcrEngine,
    val screenshot: suspend () -> List<UIMessagePart>,
    val sessionFault: () -> Pair<String, String>?,
    private val notifier: VirtualDisplayRunNotifier?,
) {
    fun fault(): Pair<String, String>? = sessionFault() ?: if (live.controlState.value != VirtualDisplayRunControlState.RUNNING)
        "SAFE_PAUSED" to "user_control" else null

    suspend fun release(reason: String) = withContext(NonCancellable) {
        try {
            live.session.close(reason)
        } finally {
            VirtualDisplayRunRegistry.unregister(live.runId, live)
            try { ocr.close() } finally { notifier?.cancel(live) }
        }
    }
}

/** Keep the virtual intent after failure or takeover so the next gesture cannot hit display zero. */
internal object SharedScreenDisplays {
    private val sessions = ConcurrentHashMap<String, SharedScreenDisplay>()
    private val virtualRuns = ConcurrentHashMap.newKeySet<String>()
    fun get(id: String?) = id?.let(sessions::get)
    fun expectsVirtual(id: String?) = id != null && id in virtualRuns
    fun reserve(id: String) { virtualRuns.add(id) }
    fun restoreIntent(id: String?, messages: List<UIMessage>) {
        if (id == null || expectsVirtual(id)) return
        val receipt = messages.asReversed().asSequence()
            .filter { it.role == app.amber.ai.core.MessageRole.ASSISTANT }
            .flatMap { it.getTools().asReversed() }
            .filter { it.toolName == "screen_open_app" }
            .flatMap { it.output }
            .mapNotNull { it.metadata }
            .firstOrNull { it["screen_owner_run"] == JsonPrimitive(id) }
        if (receipt?.get("virtual_screen_requested") == JsonPrimitive(true)) reserve(id)
    }
    fun register(display: SharedScreenDisplay) {
        sessions[display.live.runId] = display
        VirtualDisplayRunRegistry.register(display.live)
    }
    suspend fun close(id: String?, reason: String, expected: ActiveVirtualDisplayRun? = null) {
        val display = get(id) ?: return
        if (expected != null && display.live !== expected) return
        if (sessions.remove(display.live.runId, display)) display.release(reason)
    }
    suspend fun finish(id: String?, reason: String) {
        if (id == null) return
        close(id, reason)
        virtualRuns.remove(id)
    }
}

internal fun screenFault(status: String, reason: String) = textJson {
    put("status", status)
    put("reason", reason)
    put("success", false)
    put("fallback_attempted", false)
}
