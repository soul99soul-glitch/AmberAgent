package app.amber.feature.tools

import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.automation.ScreenOcrEngine
import app.amber.core.automation.display.ActiveVirtualDisplayRun
import app.amber.core.automation.display.VirtualDisplayLastFrameCache
import app.amber.core.automation.display.VirtualDisplayRunControlState
import app.amber.core.automation.display.VirtualDisplayRunNotifier
import app.amber.core.automation.display.VirtualDisplayRunRegistry
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
    initialActivityAtMs: Long = System.currentTimeMillis(),
) {
    private val lastActivityAtMsRef = AtomicLong(initialActivityAtMs)
    private val cardFiles = ConcurrentHashMap.newKeySet<File>()

    val lastActivityAtMs: Long
        get() = lastActivityAtMsRef.get()

    fun touch(nowMs: Long = System.currentTimeMillis()) {
        lastActivityAtMsRef.set(nowMs)
    }

    fun registerCardFile(file: File) {
        cardFiles.add(file)
    }

    fun fault(): Pair<String, String>? = sessionFault() ?: if (live.controlState.value != VirtualDisplayRunControlState.RUNNING)
        "SAFE_PAUSED" to "user_control" else null

    suspend fun release(reason: String) = withContext(NonCancellable) {
        // Freeze the latest frame before tearing down the display so live chat cards remain visible.
        try {
            withContext(Dispatchers.Default) {
                VirtualDisplayLastFrameCache.captureFromSource(live.runId, live.frameSource)
            }
            withContext(Dispatchers.IO) {
                VirtualDisplayLastFrameCache.persistFinalFrame(live.runId, cardFiles)
            }
        } finally {
            try {
                live.session.close(reason)
            } finally {
                VirtualDisplayRunRegistry.unregister(live.runId, live)
                try { ocr.close() } finally { notifier?.cancel(live) }
            }
        }
    }
}

/**
 * Process-scoped virtual display lifecycle manager.
 *
 * Contract 2026-12-03 §4: virtual display sessions are decoupled from a single Agent reply.
 * They remain active across turns until one of:
 * 1. Explicit user stop (`screen_stop`, takeover, emergency stop, or UI stop button),
 * 2. 5 minutes of inactivity (`IDLE_TIMEOUT_MS`), or
 * 3. App exit (`closeAll("app_exit")`).
 */
internal object SharedScreenDisplays {
    const val DEFAULT_IDLE_TIMEOUT_MS = 5 * 60 * 1_000L
    private const val WATCHDOG_POLL_INTERVAL_MS = 15_000L

    private val sessions = ConcurrentHashMap<String, SharedScreenDisplay>()
    private val virtualRuns = ConcurrentHashMap.newKeySet<String>()
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val watchdogLock = Any()
    private var watchdogJob: Job? = null

    @Volatile
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    internal var idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS

    fun get(id: String?): SharedScreenDisplay? = id?.let(sessions::get)

    fun firstActive(): SharedScreenDisplay? = sessions.values.firstOrNull()

    fun getOrFirstActive(id: String?): SharedScreenDisplay? = get(id) ?: firstActive()

    fun allActive(): List<SharedScreenDisplay> = sessions.values.toList()

    fun touch(id: String?) {
        val now = clockMs()
        val display = if (id != null) sessions[id] else null
        display?.touch(now)
    }

    fun onTurnFinished(id: String?) {
        if (id == null) return
        val display = get(id)
        if (display != null) display.touch(clockMs()) else virtualRuns.remove(id)
    }

    fun touchAll() {
        val now = clockMs()
        sessions.values.forEach { it.touch(now) }
    }

    fun expectsVirtual(id: String?) = id != null && id in virtualRuns

    fun reserve(id: String) {
        virtualRuns.add(id)
    }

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
        display.touch(clockMs())
        sessions[display.live.runId] = display
        VirtualDisplayRunRegistry.register(display.live)
        ensureWatchdogRunning()
    }

    suspend fun close(id: String?, reason: String, expected: ActiveVirtualDisplayRun? = null) {
        val display = get(id) ?: return
        if (expected != null && display.live !== expected) return
        if (sessions.remove(display.live.runId, display)) {
            display.release(reason)
        }
        stopWatchdogIfEmpty()
    }

    suspend fun finish(id: String?, reason: String) {
        if (id == null) return
        close(id, reason)
        virtualRuns.remove(id)
    }

    /** Closes every active virtual display session (e.g., on App exit). */
    suspend fun closeAll(reason: String = "app_exit") {
        val snapshot = sessions.values.toList()
        for (display in snapshot) {
            if (sessions.remove(display.live.runId, display)) {
                display.release(reason)
            }
        }
        virtualRuns.clear()
        stopWatchdogIfEmpty()
    }

    /**
     * Sweeps sessions that have been idle for at least [idleTimeoutMs].
     * Exposed internally for deterministic JVM lifecycle tests.
     */
    suspend fun expireIdleSessions(nowMs: Long = clockMs()): Int {
        val timeout = idleTimeoutMs
        var closed = 0
        val snapshot = sessions.values.toList()
        for (display in snapshot) {
            if (nowMs - display.lastActivityAtMs >= timeout) {
                if (sessions.remove(display.live.runId, display)) {
                    display.release("idle_timeout")
                    virtualRuns.remove(display.live.runId)
                    closed++
                }
            }
        }
        stopWatchdogIfEmpty()
        return closed
    }

    private fun ensureWatchdogRunning() {
        synchronized(watchdogLock) {
            if (watchdogJob?.isActive == true) return
            watchdogJob = watchdogScope.launch {
                while (isActive && sessions.isNotEmpty()) {
                    delay(minOf(WATCHDOG_POLL_INTERVAL_MS, idleTimeoutMs.coerceAtLeast(1_000L)))
                    expireIdleSessions()
                }
            }
        }
    }

    private fun stopWatchdogIfEmpty() {
        synchronized(watchdogLock) {
            if (sessions.isEmpty()) {
                watchdogJob?.cancel()
                watchdogJob = null
            }
        }
    }

    internal fun resetForTest() {
        synchronized(watchdogLock) {
            watchdogJob?.cancel()
            watchdogJob = null
        }
        sessions.clear()
        virtualRuns.clear()
        clockMs = { System.currentTimeMillis() }
        idleTimeoutMs = DEFAULT_IDLE_TIMEOUT_MS
    }
}

internal fun screenFault(status: String, reason: String) = textJson {
    put("status", status)
    put("reason", reason)
    put("success", false)
    put("fallback_attempted", false)
}
