package app.amber.core.automation

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import app.amber.feature.live.LiveScreenSnapshot
import app.amber.feature.live.LiveUiTreeProcessor
import app.amber.feature.live.LiveWindowCandidate

/** Live candidate selection and sanitized projection, separate from action validation. */
internal class LiveAccessibilityWindowReader(
    private val service: AccessibilityService,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val hardTimeoutMs: Long = ScreenAccelerationPolicy.TREE_READ_HARD_TIMEOUT_MS,
) {
    private val readTracker = ScreenTreeReadTracker(clockMs)

    @Volatile
    private var cachedSnapshot: CachedLiveSnapshot? = null

    private data class CachedLiveSnapshot(
        val ownPackageName: String,
        val maxNodes: Int,
        val capturedAtMs: Long,
        val eventRevision: Long,
        val foreground: Pair<String?, Int>?,
        val snapshot: LiveScreenSnapshot,
    )

    val lastReadTelemetry: ScreenTreeReadTelemetry?
        get() = readTracker.lastTelemetry

    fun captureLiveUiSnapshot(
        ownPackageName: String,
        maxNodes: Int = 180,
        screenEventRevision: Long = 0L,
        allowCachedSnapshot: Boolean = false,
    ): LiveScreenSnapshot? {
        val startedAt = clockMs()
        val foreground = (if (allowCachedSnapshot) service.rootInActiveWindow else null)?.let { root ->
            try {
                root.packageName?.toString() to root.windowId
            } finally {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) root.recycle()
            }
        }
        val cached = cachedSnapshot
        if (allowCachedSnapshot && cached != null &&
            cached.ownPackageName == ownPackageName &&
            cached.maxNodes == maxNodes &&
            foreground != null && cached.foreground == foreground &&
            startedAt - cached.capturedAtMs in 0..ScreenAccelerationPolicy.SNAPSHOT_REUSE_WINDOW_MS &&
            cached.eventRevision == screenEventRevision
        ) {
            return cached.snapshot
        }

        val deadlineMs = startedAt + hardTimeoutMs
        var timedOut = false
        var bestWindow: CapturedWindow? = null
        for (window in service.windows.orEmpty()) {
            if (timedOut || clockMs() >= deadlineMs) {
                timedOut = true
                break
            }
            if (window.type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER) continue
            val root = window.root ?: continue
            val snapshot = try {
                val (budget, _) = readTracker.resolveBudget(root.packageName?.toString(), maxNodes)
                captureRootWindow(
                    root = root,
                    windowTitle = window.title?.toString().orEmpty(),
                    maxNodes = budget,
                    bounds = window.boundsOrRootBounds(root),
                    deadlineMs = deadlineMs,
                    onTimeout = { timedOut = true },
                )
            } finally {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) root.recycle()
            }
            val candidate = snapshot.toCandidate(
                ownPackageName = ownPackageName,
                type = window.type,
                layer = window.layer,
                active = window.isActive,
                focused = window.isFocused,
                splitDivider = false,
            )
            if (candidate.isEligible() &&
                (bestWindow == null || candidate.selectionScore() > bestWindow.candidate.selectionScore())
            ) {
                bestWindow = snapshot.copy(candidate = candidate, windowId = window.id)
            }
        }

        val resolvedWindow = bestWindow ?: (if (timedOut || clockMs() >= deadlineMs) null else service.rootInActiveWindow)
            ?.let { root ->
                try {
                    val (budget, _) = readTracker.resolveBudget(root.packageName?.toString(), maxNodes)
                    val bounds = Rect()
                    root.getBoundsInScreen(bounds)
                    captureRootWindow(
                        root = root,
                        windowTitle = "",
                        maxNodes = budget,
                        bounds = bounds,
                        deadlineMs = deadlineMs,
                        onTimeout = { timedOut = true },
                    )
                } finally {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) root.recycle()
                }
            }
            ?.let { captured ->
                val candidate = captured.toCandidate(
                    ownPackageName = ownPackageName,
                    type = AccessibilityWindowInfo.TYPE_APPLICATION,
                    layer = 0,
                    active = true,
                    focused = true,
                    splitDivider = false,
                )
                captured.copy(candidate = candidate).takeIf { candidate.isEligible() }
            }

        val elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L)
        timedOut = timedOut || elapsedMs >= hardTimeoutMs
        val resolvedPackage = resolvedWindow?.packageName ?: foreground?.first.orEmpty()
        val (resolvedBudget, lightweight) = readTracker.resolveBudget(resolvedPackage, maxNodes)
        readTracker.recordRead(
            packageName = resolvedPackage,
            requestedMaxNodes = maxNodes,
            effectiveMaxNodes = resolvedBudget,
            nodeCount = resolvedWindow?.nodeCount ?: 0,
            durationMs = elapsedMs,
            lightweightApplied = lightweight,
            timedOut = timedOut,
        )
        val liveSnapshot = resolvedWindow?.takeUnless { timedOut }?.toSnapshot()
        cachedSnapshot = if (!allowCachedSnapshot || liveSnapshot == null) null else CachedLiveSnapshot(
            ownPackageName = ownPackageName,
            maxNodes = maxNodes,
            capturedAtMs = startedAt,
            eventRevision = screenEventRevision,
            foreground = foreground,
            snapshot = liveSnapshot,
        )
        return liveSnapshot
    }

    private fun captureRootWindow(
        root: AccessibilityNodeInfo,
        windowTitle: String,
        maxNodes: Int,
        bounds: Rect,
        deadlineMs: Long,
        onTimeout: () -> Unit,
    ): CapturedWindow {
        val lines = mutableListOf<String>()
        val visibleTexts = linkedSetOf<String>()
        var visited = 0
        var expired = false
        var title = LiveUiTreeProcessor.sanitizeText(windowTitle)

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (visited >= maxNodes) return
            if (clockMs() >= deadlineMs) {
                expired = true
                onTimeout()
                return
            }
            visited++

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val text = if (node.isPassword) "" else LiveUiTreeProcessor.sanitizeText(node.text?.toString().orEmpty())
            val description = if (node.isPassword) "" else LiveUiTreeProcessor.sanitizeText(node.contentDescription?.toString().orEmpty())
            if (title.isBlank() && text.isNotBlank()) {
                title = text.take(80)
            }
            if (node.isVisibleToUser) {
                listOf(text, description)
                    .filter { it.isNotBlank() && it != "[已隐藏敏感内容]" }
                    .forEach { visibleTexts += it }
            }

            val className = node.className?.toString().orEmpty()
            val viewId = node.viewIdResourceName.orEmpty()
            val parts = buildList {
                if (className.isNotBlank()) add("class=$className")
                if (viewId.isNotBlank()) add("id=$viewId")
                if (text.isNotBlank()) add("text=$text")
                if (description.isNotBlank()) add("desc=$description")
                add("bounds=${rect.toShortString()}")
                if (node.isClickable) add("clickable=true")
                if (node.isFocused) add("focused=true")
                if (node.isEditable) add("editable=true")
            }
            lines += "${"  ".repeat(depth)}- ${parts.joinToString(" | ")}"

            repeat(node.childCount) { index ->
                if (expired || visited >= maxNodes) return
                if (clockMs() >= deadlineMs) {
                    expired = true
                    onTimeout()
                    return
                }
                node.getChild(index)?.let { child ->
                    try {
                        visit(child, depth + 1)
                    } finally {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) child.recycle()
                    }
                }
            }
        }

        visit(root, 0)
        val packageName = root.packageName?.toString().orEmpty()
        val uiTree = LiveUiTreeProcessor.sanitizeUiTree(lines.joinToString("\n"))
        val visibleText = visibleTexts.joinToString("\n").take(8_000)
        return CapturedWindow(
            packageName = packageName,
            appLabel = appLabel(packageName),
            title = title,
            uiTree = uiTree,
            visibleText = visibleText,
            contentText = LiveUiTreeProcessor.compressContentText(visibleText, uiTree),
            nodeCount = visited,
            bounds = Rect(bounds),
        )
    }

    @Suppress("DEPRECATION")
    private fun appLabel(packageName: String): String {
        if (packageName.isBlank()) return ""
        return runCatching {
            val info = service.packageManager.getApplicationInfo(packageName, 0)
            service.packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(packageName)
    }

    private fun CapturedWindow.toSnapshot(): LiveScreenSnapshot =
        LiveScreenSnapshot(
            packageName = packageName,
            appLabel = appLabel,
            title = title,
            uiTree = uiTree,
            visibleText = visibleText,
            contentText = contentText,
            windowDebugLabel = candidate.debugLabel(),
            nodeCount = nodeCount,
            windowId = windowId,
        )

    private fun CapturedWindow.toCandidate(
        ownPackageName: String,
        type: Int,
        layer: Int,
        active: Boolean,
        focused: Boolean,
        splitDivider: Boolean,
    ): LiveWindowCandidate =
        LiveWindowCandidate(
            type = type,
            packageName = packageName,
            appLabel = appLabel,
            title = title,
            area = bounds.area(),
            visibleTextLength = contentText.length,
            visibleTextCount = contentText.lineSequence().count { it.isNotBlank() },
            nodeCount = nodeCount,
            layer = layer,
            active = active,
            focused = focused,
            ownApp = packageName == ownPackageName,
            splitDivider = splitDivider,
            systemLike = isSystemLikeWindow(type, packageName, appLabel, title),
        )

    private fun AccessibilityWindowInfo.boundsOrRootBounds(root: AccessibilityNodeInfo): Rect {
        val bounds = Rect()
        getBoundsInScreen(bounds)
        if (bounds.area() > 0) return bounds
        root.getBoundsInScreen(bounds)
        return bounds
    }

    private fun Rect.area(): Int =
        width().coerceAtLeast(0) * height().coerceAtLeast(0)

    private fun isSystemLikeWindow(type: Int, packageName: String, appLabel: String, title: String): Boolean {
        if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true
        if (type == AccessibilityWindowInfo.TYPE_SYSTEM) return true
        val lower = listOf(packageName, appLabel, title).joinToString(" ").lowercase()
        return packageName in systemWindowPackages ||
            "canvas window" in lower ||
            "分屏分割线" in lower ||
            "split" in lower && "divider" in lower
    }

    private val systemWindowPackages = setOf(
        "android", "com.android.systemui", "com.miui.systemui", "com.miui.home", "com.miui.securitycenter",
    )
}

private data class CapturedWindow(
    val packageName: String,
    val appLabel: String,
    val title: String,
    val uiTree: String,
    val visibleText: String,
    val contentText: String,
    val nodeCount: Int,
    val bounds: Rect,
    /** 候选窗口 id（takeScreenshotOfWindow 用）；fallback 路径为 -1。 */
    val windowId: Int = -1,
    val candidate: LiveWindowCandidate = LiveWindowCandidate(
        type = 0,
        packageName = packageName,
        appLabel = appLabel,
        title = title,
        area = bounds.width().coerceAtLeast(0) * bounds.height().coerceAtLeast(0),
        visibleTextLength = contentText.length,
        visibleTextCount = contentText.lineSequence().count { it.isNotBlank() },
        nodeCount = nodeCount,
    ),
)
