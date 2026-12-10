package app.amber.core.automation

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/** Existing bounded text/tree reads used by approved primitive tools. */
internal class AccessibilityLegacyTreeReader(
    private val service: AccessibilityService,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val hardTimeoutMs: Long = ScreenAccelerationPolicy.TREE_READ_HARD_TIMEOUT_MS,
) {
    private val readTracker = ScreenTreeReadTracker(clockMs)

    fun activePackageName(): String? {
        val root = service.rootInActiveWindow ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) root.recycle()
        }
    }

    fun dumpUiTree(maxNodes: Int): String {
        val root = service.rootInActiveWindow ?: return ""
        val pkg = root.packageName?.toString().orEmpty()
        val startedAt = clockMs()
        val deadlineMs = startedAt + hardTimeoutMs
        val (effectiveMaxNodes, lightweight) = readTracker.resolveBudget(pkg, maxNodes)
        val lines = mutableListOf<String>()
        var timedOut = false

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (lines.size >= effectiveMaxNodes) return
            if (clockMs() >= deadlineMs) {
                timedOut = true
                return
            }
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val label = listOfNotNull(
                node.className?.toString(),
                node.viewIdResourceName,
                node.text?.toString()?.takeIf { it.isNotBlank() },
                node.contentDescription?.toString()?.takeIf { it.isNotBlank() },
            ).joinToString(" | ")
            lines += "${"  ".repeat(depth)}- $label bounds=$rect clickable=${node.isClickable} focused=${node.isFocused}"
            repeat(node.childCount) { index ->
                if (lines.size >= effectiveMaxNodes || timedOut) return
                if (clockMs() >= deadlineMs) {
                    timedOut = true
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
        try {
            visit(root, 0)
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) root.recycle()
        }
        timedOut = timedOut || clockMs() >= deadlineMs
        readTracker.recordRead(
            packageName = pkg,
            requestedMaxNodes = maxNodes,
            effectiveMaxNodes = effectiveMaxNodes,
            nodeCount = lines.size,
            durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
            lightweightApplied = lightweight,
            timedOut = timedOut,
        )
        return if (timedOut) "" else lines.joinToString("\n")
    }

    fun findTextNodes(query: String, maxNodes: Int): List<AccessibilityTextMatch> {
        val needle = query.trim()
        if (needle.isBlank()) return emptyList()
        val root = service.rootInActiveWindow ?: return emptyList()
        val pkg = root.packageName?.toString().orEmpty()
        val startedAt = clockMs()
        val deadlineMs = startedAt + hardTimeoutMs
        val (effectiveMaxNodes, lightweight) = readTracker.resolveBudget(pkg, maxNodes)
        val results = mutableListOf<AccessibilityTextMatch>()
        var visited = 0
        var timedOut = false

        fun visit(node: AccessibilityNodeInfo) {
            if (visited >= effectiveMaxNodes) return
            if (clockMs() >= deadlineMs) {
                timedOut = true
                return
            }
            visited++
            val text = node.text?.toString().orEmpty()
            val description = node.contentDescription?.toString().orEmpty()
            val haystack = "$text\n$description"
            if (haystack.contains(needle, ignoreCase = true)) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                results += AccessibilityTextMatch(
                    text = text,
                    contentDescription = description,
                    className = node.className?.toString().orEmpty(),
                    viewId = node.viewIdResourceName,
                    bounds = Rect(rect),
                    clickable = node.isClickable,
                    enabled = node.isEnabled,
                )
            }
            repeat(node.childCount) { index ->
                if (visited >= effectiveMaxNodes || timedOut) return
                if (clockMs() >= deadlineMs) {
                    timedOut = true
                    return
                }
                node.getChild(index)?.let { child ->
                    try {
                        visit(child)
                    } finally {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) child.recycle()
                    }
                }
            }
        }

        try {
            visit(root)
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) root.recycle()
        }
        timedOut = timedOut || clockMs() >= deadlineMs
        readTracker.recordRead(
            packageName = pkg,
            requestedMaxNodes = maxNodes,
            effectiveMaxNodes = effectiveMaxNodes,
            nodeCount = visited,
            durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
            lightweightApplied = lightweight,
            timedOut = timedOut,
        )
        return if (timedOut) emptyList() else results
    }
}
