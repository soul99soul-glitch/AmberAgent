package app.amber.core.automation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.amber.core.jev.JevLimits
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream

/**
 * Action-tiered settle profiles modeled after Poki 0.5.4:
 * avoids one-size-fits-all 450–600ms dead sleeps by matching settle wait to action type
 * and returning early when an Accessibility screen event signals UI change.
 */
enum class ScreenActionTier(
    val initialSettleMs: Long,
    val pollIntervalMs: Long,
    val maxSettleMs: Long,
) {
    /** Text entry or hardware/global keys (back/home): UI updates almost immediately. */
    INPUT_OR_KEY(initialSettleMs = 80L, pollIntervalMs = 80L, maxSettleMs = 360L),

    /** Regular tap / long-press: medium transition wait with fast event wake-up. */
    CLICK(initialSettleMs = 150L, pollIntervalMs = 100L, maxSettleMs = 750L),

    /** Swipe / scroll / fling: wait slightly longer for inertia to settle. */
    SCROLL(initialSettleMs = 220L, pollIntervalMs = 120L, maxSettleMs = 1_050L),

    /** App launch or foreground package switch. */
    APP_SWITCH(initialSettleMs = 200L, pollIntervalMs = 120L, maxSettleMs = 1_500L),
}

data class ScreenTreeReadTelemetry(
    val packageName: String,
    val requestedMaxNodes: Int,
    val effectiveMaxNodes: Int,
    val nodeCount: Int,
    val durationMs: Long,
    val lightweightApplied: Boolean,
    val timedOut: Boolean,
)

/**
 * Poki-inspired Android screen-control acceleration policies:
 * 1. Lightweight accessibility node budget (<=300 nodes) + 2s hard timeout for 10 heavy-list apps
 *    and first read after a foreground switch.
 * 2. Action-tiered, event-driven adaptive settle.
 * 3. Deterministic single-step short-circuit detection.
 * 4. Compact historical screen-step summaries & low-res vision frame slimming.
 */
object ScreenAccelerationPolicy {
    const val LIGHTWEIGHT_NODE_BUDGET = 300
    const val HEAVY_APP_FIRST_READ_NODE_BUDGET = 220
    const val TREE_READ_HARD_TIMEOUT_MS = 2_000L
    const val SLOW_TREE_READ_THRESHOLD_MS = 800L
    const val SNAPSHOT_REUSE_WINDOW_MS = 350L
    const val VISION_FRAME_MAX_EDGE_PX = 720
    const val VISION_FRAME_JPEG_QUALITY = 65

    /**
     * 10 heavy-list Chinese consumer apps whose full accessibility trees routinely exceed
     * thousands of RecyclerView/WebView nodes and stall naive tree walks.
     */
    val HEAVY_LIST_APP_PACKAGES: Set<String> = setOf(
        "com.tencent.mm",              // 微信
        "com.xingin.xhs",              // 小红书
        "com.taobao.taobao",           // 淘宝
        "com.ss.android.ugc.aweme",    // 抖音
        "com.xunmeng.pinduoduo",       // 拼多多
        "com.jingdong.app.mall",       // 京东
        "com.sankuai.meituan",         // 美团
        "tv.danmaku.bili",             // B站
        "com.sina.weibo",              // 微博
        "com.eg.android.AlipayGphone", // 支付宝
    )

    fun isHeavyListApp(packageName: String?): Boolean {
        val clean = packageName?.trim().orEmpty()
        return clean.isNotEmpty() && clean in HEAVY_LIST_APP_PACKAGES
    }

    fun resolveNodeBudget(
        packageName: String?,
        requestedMaxNodes: Int,
        isFirstReadAfterSwitch: Boolean,
        previousReadDurationMs: Long = 0L,
    ): Pair<Int, Boolean> {
        val safeRequested = requestedMaxNodes.coerceAtLeast(1)
        val heavy = isHeavyListApp(packageName)
        val slow = previousReadDurationMs >= SLOW_TREE_READ_THRESHOLD_MS
        val lightweight = heavy || isFirstReadAfterSwitch || slow
        if (!lightweight) return safeRequested to false
        val cap = if (heavy && isFirstReadAfterSwitch) {
            HEAVY_APP_FIRST_READ_NODE_BUDGET
        } else {
            LIGHTWEIGHT_NODE_BUDGET
        }
        return minOf(safeRequested, cap) to true
    }

    fun tierFor(actionKind: ScreenActionKind): ScreenActionTier = when (actionKind) {
        ScreenActionKind.TYPE -> ScreenActionTier.INPUT_OR_KEY
        ScreenActionKind.CLICK -> ScreenActionTier.CLICK
        ScreenActionKind.SCROLL_FORWARD,
        ScreenActionKind.SCROLL_BACKWARD,
        -> ScreenActionTier.SCROLL
    }
}

/**
 * Stateful tracker per accessibility reader recording last package, last read duration,
 * and last telemetry so heavy apps & foreground switches start light and adapt automatically.
 */
internal class ScreenTreeReadTracker(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    @Volatile
    var lastPackageName: String = ""
        private set

    @Volatile
    var lastReadDurationMs: Long = 0L
        private set

    @Volatile
    var lastReadAtMs: Long = 0L
        private set

    @Volatile
    var lastTelemetry: ScreenTreeReadTelemetry? = null
        private set

    fun isFirstReadAfterSwitch(packageName: String?): Boolean {
        val clean = packageName?.trim().orEmpty()
        if (clean.isEmpty()) return false
        return lastPackageName.isEmpty() || lastPackageName != clean
    }

    fun resolveBudget(packageName: String?, requestedMaxNodes: Int): Pair<Int, Boolean> {
        val firstSwitch = isFirstReadAfterSwitch(packageName)
        return ScreenAccelerationPolicy.resolveNodeBudget(
            packageName = packageName,
            requestedMaxNodes = requestedMaxNodes,
            isFirstReadAfterSwitch = firstSwitch,
            previousReadDurationMs = if (firstSwitch) 0L else lastReadDurationMs,
        )
    }

    fun recordRead(
        packageName: String,
        requestedMaxNodes: Int,
        effectiveMaxNodes: Int,
        nodeCount: Int,
        durationMs: Long,
        lightweightApplied: Boolean,
        timedOut: Boolean,
    ): ScreenTreeReadTelemetry {
        val now = clockMs()
        val cleanPkg = packageName.trim()
        if (cleanPkg.isNotEmpty()) {
            lastPackageName = cleanPkg
        }
        lastReadDurationMs = durationMs.coerceAtLeast(0L)
        lastReadAtMs = now
        val telemetry = ScreenTreeReadTelemetry(
            packageName = cleanPkg,
            requestedMaxNodes = requestedMaxNodes,
            effectiveMaxNodes = effectiveMaxNodes,
            nodeCount = nodeCount,
            durationMs = lastReadDurationMs,
            lightweightApplied = lightweightApplied,
            timedOut = timedOut,
        )
        lastTelemetry = telemetry
        return telemetry
    }
}

/**
 * Event-driven adaptive settle utilities replacing rigid sleep loops.
 */
object ScreenSettlePolicy {
    /**
     * Waits up to [maxWaitMs], returning early as soon as [screenEvents] emits an event whose
     * timestamp is >= [sinceMs] (plus a tiny 40ms frame-commit grace period so layout completes).
     */
    suspend fun awaitEventOrDelay(
        maxWaitMs: Long,
        sinceMs: Long,
        screenEvents: Flow<AmberAccessibilityService.ScreenEvent>? = AmberAccessibilityService.screenEvents,
        commitGraceMs: Long = 35L,
        packageName: String? = null,
    ): Boolean {
        val safeWait = maxWaitMs.coerceAtLeast(0L)
        if (safeWait == 0L) return false
        if (screenEvents == null) {
            delay(safeWait)
            return false
        }
        val received = withTimeoutOrNull(safeWait) {
            screenEvents.firstOrNull { event ->
                event.atMillis >= sinceMs && (packageName == null || event.packageName == packageName)
            }
        }
        if (received != null) {
            if (commitGraceMs > 0L) {
                delay(minOf(commitGraceMs, safeWait))
            }
            return true
        }
        return false
    }

    /**
     * Action-tiered settle that reads a post-action snapshot once after the tier's initial wait
     * (or early screen event). If the snapshot already changed (`after.id != previousSnapshotId`),
     * returns it immediately so the caller reuses it with zero duplicate tree read.
     */
    suspend fun <T> settleAndCapture(
        tier: ScreenActionTier,
        previousId: String?,
        sinceMs: Long = System.currentTimeMillis(),
        screenEvents: Flow<AmberAccessibilityService.ScreenEvent>? = AmberAccessibilityService.screenEvents,
        packageName: String? = null,
        capture: suspend () -> T?,
        idOf: (T) -> String?,
        initialWaitMs: Long? = null,
    ): T? {
        val initialWait = initialWaitMs?.coerceAtMost(tier.maxSettleMs) ?: tier.initialSettleMs
        awaitEventOrDelay(
            maxWaitMs = initialWait,
            sinceMs = sinceMs,
            screenEvents = screenEvents,
            packageName = packageName,
        )
        var latest = capture() ?: return null
        if (previousId == null || idOf(latest) != previousId) {
            return latest
        }
        // Single bounded follow-up if the UI hasn't committed yet.
        val remainingBudget = tier.maxSettleMs - initialWait
        if (remainingBudget > 0L) {
            awaitEventOrDelay(
                maxWaitMs = minOf(tier.pollIntervalMs * 2, remainingBudget),
                sinceMs = System.currentTimeMillis(),
                screenEvents = screenEvents,
                packageName = packageName,
            )
            latest = capture() ?: latest
        }
        return latest
    }
}

/**
 * Deterministic single-step short-circuit policy for unambiguous phone control actions
 * (open_app, back, home, single explicit directional swipe/scroll).
 */
object ScreenShortCircuitPolicy {
    private val explicitScrollDown = Regex("""(?:向下|往下)滚动(?:一下|一次|一屏)?|scroll\s+down(?:\s+once)?""", RegexOption.IGNORE_CASE)
    private val explicitScrollUp = Regex("""(?:向上|往上)滚动(?:一下|一次|一屏)?|scroll\s+up(?:\s+once)?""", RegexOption.IGNORE_CASE)

    fun canShortCircuitJevStep(
        goal: String,
        actionKind: ScreenActionKind,
        dispatchedCount: Int,
        beforeSnapshotId: String,
        afterSnapshotId: String,
        samePackage: Boolean,
    ): Boolean {
        if (!samePackage || dispatchedCount != 1) return false
        if (beforeSnapshotId == afterSnapshotId) return false
        val normalized = goal.trim().trimEnd('。', '！', '!', '.').trim()
        // AX forward/backward describe content scroll, not finger motion or horizontal gestures.
        return when (actionKind) {
            ScreenActionKind.SCROLL_FORWARD -> explicitScrollDown.matches(normalized)
            ScreenActionKind.SCROLL_BACKWARD -> explicitScrollUp.matches(normalized)
            else -> false
        }
    }
}

/**
 * Slims multi-step & voice screen-control model context:
 * - Summarizes historical screen-control tool outputs into compact 1-line summaries
 * - Downscales screenshots to compact low-res JPEG (<= 720px longest edge) for vision reasoning
 */
object ScreenVisionFrameSlimmer {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    val SCREEN_CONTROL_TOOLS: Set<String> = setOf(
        "screen_read_ui",
        "screen_screenshot",
        "screen_click",
        "screen_long_click",
        "screen_swipe",
        "screen_input_text",
        "screen_back",
        "screen_home",
        "screen_tap_text",
        "screen_find_text",
        "screen_wait_for_text",
        "screen_scroll_until",
        "screen_open_app",
        "screen_run_goal",
        "screen_run_flow",
        "device_screen_snapshot",
    )

    fun isScreenControlTool(toolName: String): Boolean = toolName in SCREEN_CONTROL_TOOLS

    /**
     * Converts a verbose historical screen tool JSON output (e.g. a 5KB UI tree or screenshot metadata)
     * into a compact 1-line summary so only the newest screen state carries full detail.
     */
    fun compactHistoricalToolOutput(toolName: String, rawText: String): String {
        val trimmed = rawText.trim()
        if (trimmed.length <= 160) return trimmed

        val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
        if (obj != null) {
            return formatCompactJsonSummary(toolName, obj, trimmed.length)
        }
        return "[历史控屏摘要] $toolName -> ${trimmed.replace('\n', ' ').take(120)}…"
    }

    private fun formatCompactJsonSummary(
        toolName: String,
        obj: JsonObject,
        originalLength: Int,
    ): String {
        val fields = mutableListOf<String>()
        obj["status"]?.let { it as? JsonPrimitive }?.contentOrNull?.let { fields.add("status=$it") }
        obj["success"]?.let { it as? JsonPrimitive }?.contentOrNull?.let { fields.add("success=$it") }
        obj["package_name"]?.let { it as? JsonPrimitive }?.contentOrNull?.let { fields.add("pkg=$it") }
        obj["found"]?.let { it as? JsonPrimitive }?.contentOrNull?.let { fields.add("found=$it") }
        obj["verify_text_found"]?.let { it as? JsonPrimitive }?.contentOrNull?.let { fields.add("verified=$it") }
        obj["swipes"]?.let { it as? JsonPrimitive }?.contentOrNull?.let { fields.add("swipes=$it") }
        obj["reason"]?.let { it as? JsonPrimitive }?.contentOrNull?.let { fields.add("reason=$it") }
        obj["ui_tree"]?.let { it as? JsonPrimitive }?.contentOrNull?.let { tree ->
            val lineCount = tree.lineSequence().count { it.isNotBlank() }
            fields.add("ui_lines=$lineCount")
        }
        obj["path"]?.let { it as? JsonPrimitive }?.contentOrNull?.let { path ->
            fields.add("frame=${path.substringAfterLast('/')}")
        }
        val summary = if (fields.isNotEmpty()) {
            fields.joinToString(", ")
        } else {
            "chars=$originalLength"
        }
        return "[历史控屏摘要] $toolName($summary)"
    }

    /**
     * Downscales a PNG/JPEG bitmap byte array to <= [maxEdgePx] longest edge JPEG for fast VLM transport.
     * Returns null if decoding/encoding fails (caller keeps original).
     */
    fun compressLowResJpeg(
        sourceBytes: ByteArray,
        maxEdgePx: Int = ScreenAccelerationPolicy.VISION_FRAME_MAX_EDGE_PX,
        quality: Int = ScreenAccelerationPolicy.VISION_FRAME_JPEG_QUALITY,
    ): ByteArray? {
        if (sourceBytes.isEmpty()) return null
        val decoded = runCatching { BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size) }.getOrNull()
            ?: return null
        return try {
            val longest = maxOf(decoded.width, decoded.height)
            val target = if (longest > maxEdgePx && longest > 0) {
                val scale = maxEdgePx.toFloat() / longest.toFloat()
                val w = (decoded.width * scale).toInt().coerceAtLeast(1)
                val h = (decoded.height * scale).toInt().coerceAtLeast(1)
                if (minOf(w, h) < JevLimits.MIN_IMAGE_EDGE_PX) return null
                Bitmap.createScaledBitmap(decoded, w, h, true)
            } else {
                decoded
            }
            try {
                ByteArrayOutputStream().use { out ->
                    if (target.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(30, 90), out)) {
                        out.toByteArray()
                    } else {
                        null
                    }
                }
            } finally {
                if (target !== decoded) target.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }
}
