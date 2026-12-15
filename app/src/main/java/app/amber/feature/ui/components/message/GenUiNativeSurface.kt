package app.amber.feature.ui.components.message

import android.app.DatePickerDialog
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.core.ai.generative.GenUiAndroidRuntime
import app.amber.core.ai.generative.GenUiEvaluationResult
import app.amber.core.ai.generative.GenUiEventReceipt
import app.amber.core.ai.generative.GenUiFormulaEngine
import app.amber.core.ai.generative.GenUiNativeContract
import app.amber.core.ai.generative.GenUiPrimitiveType
import app.amber.core.ai.generative.GenUiSurfaceSnapshot
import app.amber.core.utils.openUrl
import app.amber.feature.ui.pages.chat.LocalChatTheme
import app.amber.feature.ui.theme.LocalAmberTokens
import com.composables.icons.lucide.Calendar
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ExternalLink
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RotateCcw
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.round

/**
 * Current-branch `amber.genui.event` receipts appearing strictly after the current assistant message.
 */
internal val LocalGenUiBranchReceipts = staticCompositionLocalOf<List<GenUiEventReceipt>> { emptyList() }

/**
 * Host writer for GenUI 2.0 confirmed actions: appends a user message carrying readable summary
 * text + `metadata["amber.genui.event"]` via the existing conversation writer without touching
 * the composer text input.
 */
internal val LocalGenUiEventSubmitter =
    staticCompositionLocalOf<((summaryText: String, eventJson: String) -> Boolean)?> { null }

/**
 * In-memory per-surface draft store keyed by `(sourceMessageId, surfaceId, revision)`.
 * Preserves local user edits across recompositions and late snapshot updates; never writes across devices.
 */
internal object GenUiDraftStore {
    private const val MAX_ENTRIES = 64

    data class DraftState(
        val overrides: LinkedHashMap<String, JsonElement> = LinkedHashMap(),
        val tabSelections: LinkedHashMap<String, String> = LinkedHashMap(),
        var pendingEventId: String = newEventId(),
        val submittedAskEventIds: LinkedHashSet<String> = LinkedHashSet(),
        var localSubmitted: Boolean = false,
    )

    private val entries = object : LinkedHashMap<String, DraftState>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DraftState>?): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun obtain(key: String): DraftState = entries.getOrPut(key) { DraftState() }

    @Synchronized
    fun reset(key: String) {
        val state = obtain(key)
        state.overrides.clear()
        state.pendingEventId = newEventId()
    }

    @Synchronized
    fun clearAllForTest() {
        entries.clear()
    }

    fun newEventId(): String = "evt_${UUID.randomUUID().toString().replace("-", "").take(12)}"
}

/**
 * Unified entry point for rendering a persisted or live `amber.genui.surface` metadata payload.
 * Validates on every read; bad or unsupported snapshots cleanly degrade to readable fallback text.
 */
@Composable
internal fun GenUiSurfaceHost(
    rawSurfaceJson: String,
    fallbackText: String,
    modifier: Modifier = Modifier,
    onFallbackAction: (String) -> Unit = {},
) {
    val settings = app.amber.feature.ui.context.LocalSettings.current.agentRuntime.generativeUi
    val liveMaxChars = remember(settings.maxWidgetCodeChars) {
        GenUiAndroidRuntime.effectiveLiveMaxChars(settings)
    }
    val outcome = remember(rawSurfaceJson, liveMaxChars) {
        GenUiAndroidRuntime.decodeValidatedSurface(rawSurfaceJson, maxLiveChars = liveMaxChars)
    }
    val snapshot = outcome.snapshot
    if (!settings.enabled || !outcome.valid || snapshot == null) {
        Text(
            text = fallbackText.ifBlank { outcome.fallbackText },
            style = MaterialTheme.typography.bodyMedium,
            color = LocalAmberTokens.current.ink,
            modifier = modifier,
        )
        return
    }
    when (snapshot.mode) {
        GenUiNativeContract.MODE_NATIVE -> {
            GenUiNativeSurface(
                snapshot = snapshot,
                modifier = modifier,
                onFallbackAction = onFallbackAction,
            )
        }
        GenUiNativeContract.MODE_LIVE -> {
            // Wave 3 mounts GenUiLiveSurface here; until W3 live gate is active, render clean fallback.
            GenUiLiveFallbackCard(
                snapshot = snapshot,
                modifier = modifier,
            )
        }
        else -> {
            Text(
                text = snapshot.fallback,
                style = MaterialTheme.typography.bodyMedium,
                color = LocalAmberTokens.current.ink,
                modifier = modifier,
            )
        }
    }
}

@Composable
internal fun GenUiLiveFallbackCard(
    snapshot: GenUiSurfaceSnapshot,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalAmberTokens.current
    val chatTheme = LocalChatTheme.current
    val cardBg = chatTheme.widgetCanvas.takeIf { it.isSpecified } ?: tokens.surface
    val borderColor = chatTheme.surfaceEdge.takeIf { it.isSpecified } ?: tokens.line
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = cardBg,
        contentColor = tokens.ink,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Text(
            text = snapshot.fallback,
            style = MaterialTheme.typography.bodyMedium,
            color = tokens.ink,
            modifier = Modifier.padding(14.dp),
        )
    }
}

/**
 * Native Jetpack Compose renderer for all 16 GenUI 2.0 primitives with local reactive formula
 * evaluation, per-surface draft isolation, and branch-aware receipt locking.
 */
@Composable
internal fun GenUiNativeSurface(
    snapshot: GenUiSurfaceSnapshot,
    modifier: Modifier = Modifier,
    onFallbackAction: (String) -> Unit = {},
) {
    val draftKey = remember(snapshot.sourceMessageId, snapshot.surfaceId, snapshot.revision) {
        "${snapshot.sourceMessageId}|${snapshot.surfaceId}|${snapshot.revision}"
    }
    val draftState = remember(draftKey) { GenUiDraftStore.obtain(draftKey) }
    var draftVersion by remember(draftKey) { mutableIntStateOf(0) }
    val branchReceipts = LocalGenUiBranchReceipts.current
    val eventSubmitter = LocalGenUiEventSubmitter.current

    val matchingReceipts = remember(branchReceipts, snapshot.surfaceId, snapshot.revision, snapshot.sourceMessageId) {
        branchReceipts.filter { receipt ->
            receipt.surfaceId == snapshot.surfaceId &&
                receipt.revision == snapshot.revision &&
                (snapshot.sourceMessageId.isEmpty() || receipt.sourceMessageId == snapshot.sourceMessageId)
        }
    }
    val isSubmitLocked = remember(matchingReceipts, draftVersion) {
        draftState.localSubmitted || matchingReceipts.any { it.action == "submit" }
    }

    // Merge defaults with user draft overrides (draft always wins over late snapshot updates).
    val effectiveData: Map<String, JsonElement> = remember(snapshot.data, draftVersion) {
        LinkedHashMap<String, JsonElement>(snapshot.data).apply {
            for ((k, v) in draftState.overrides) {
                put(k, v)
            }
        }
    }

    // Incremental dependency-driven formula evaluation.
    var lastEval by remember(draftKey) { mutableStateOf<GenUiEvaluationResult?>(null) }
    var lastChangedKeys by remember(draftKey) { mutableStateOf<Set<String>?>(null) }
    val evalResult: GenUiEvaluationResult = remember(effectiveData, snapshot.computed, draftVersion) {
        val prev = lastEval
        val changed = if (prev == null) null else lastChangedKeys
        val next = GenUiFormulaEngine.evaluate(
            data = effectiveData,
            computed = snapshot.computed,
            previousValues = prev?.values.orEmpty(),
            previousErrors = prev?.errors.orEmpty(),
            changedDataKeys = changed,
        )
        lastEval = next
        lastChangedKeys = null
        next
    }

    val onUpdateData: (String, JsonElement) -> Unit = remember(draftKey) {
        { key, value ->
            draftState.overrides[key] = value
            draftState.pendingEventId = GenUiDraftStore.newEventId()
            lastChangedKeys = setOf(key)
            draftVersion++
        }
    }

    val onSelectTab: (String, String, String?) -> Unit = remember(draftKey) {
        { nodeId, tabId, optionalBind ->
            draftState.tabSelections[nodeId] = tabId
            if (optionalBind != null && optionalBind.startsWith("/data/")) {
                val dataKey = optionalBind.removePrefix("/data/")
                draftState.overrides[dataKey] = JsonPrimitive(tabId)
                lastChangedKeys = setOf(dataKey)
            }
            draftVersion++
        }
    }

    val onAction: (action: String, label: String, fields: List<String>) -> Unit = remember(
        snapshot,
        effectiveData,
        evalResult,
        isSubmitLocked,
        eventSubmitter,
        onFallbackAction,
    ) {
        { action, label, fields ->
            when (action) {
                "reset" -> {
                    GenUiDraftStore.reset(draftKey)
                    lastChangedKeys = null
                    lastEval = null
                    draftVersion++
                }
                "submit", "ask" -> {
                    if (action == "submit" && isSubmitLocked) {
                        // Submit is at-most-once per (sourceMessageId, surfaceId, revision).
                    } else {
                        val eventId = draftState.pendingEventId
                        val duplicateAsk = action == "ask" && (
                            eventId in draftState.submittedAskEventIds ||
                                matchingReceipts.any { it.eventId == eventId }
                            )
                        if (!duplicateAsk) {
                            val submission = GenUiAndroidRuntime.buildEventSubmission(
                                snapshot = snapshot,
                                draftData = effectiveData,
                                evalResult = evalResult,
                                action = action,
                                actionLabel = label,
                                fields = fields,
                                eventId = eventId,
                            )
                            if (submission != null) {
                                val accepted = if (eventSubmitter != null) {
                                    eventSubmitter(submission.summaryText, submission.eventJson)
                                } else {
                                    onFallbackAction(submission.summaryText)
                                    true
                                }
                                if (accepted) {
                                    if (action == "submit") {
                                        draftState.localSubmitted = true
                                    } else {
                                        draftState.submittedAskEventIds.add(eventId)
                                    }
                                    draftVersion++
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val rootNode = snapshot.nodes[snapshot.root]
    if (rootNode == null) {
        Text(
            text = snapshot.fallback,
            style = MaterialTheme.typography.bodyMedium,
            color = LocalAmberTokens.current.ink,
            modifier = modifier,
        )
        return
    }

    val renderContext = GenUiRenderContext(
        snapshot = snapshot,
        data = effectiveData,
        evalResult = evalResult,
        tabSelections = draftState.tabSelections,
        isSubmitLocked = isSubmitLocked,
        onUpdateData = onUpdateData,
        onSelectTab = onSelectTab,
        onAction = onAction,
    )

    Box(modifier = modifier.fillMaxWidth()) {
        GenUiNodeRenderer(
            nodeId = snapshot.root,
            ctx = renderContext,
            depth = 0,
        )
    }
}

private data class GenUiRenderContext(
    val snapshot: GenUiSurfaceSnapshot,
    val data: Map<String, JsonElement>,
    val evalResult: GenUiEvaluationResult,
    val tabSelections: Map<String, String>,
    val isSubmitLocked: Boolean,
    val onUpdateData: (String, JsonElement) -> Unit,
    val onSelectTab: (String, String, String?) -> Unit,
    val onAction: (action: String, label: String, fields: List<String>) -> Unit,
) {
    fun resolveBind(bind: String?): Pair<JsonElement?, Boolean> {
        if (bind == null) return null to false
        return when {
            bind.startsWith("/data/") -> data[bind.removePrefix("/data/")] to false
            bind.startsWith("/computed/") -> {
                val key = bind.removePrefix("/computed/")
                if (key in evalResult.errors) {
                    null to true
                } else {
                    evalResult.values[key] to false
                }
            }
            else -> null to false
        }
    }

    fun hasDisplayedFormulaError(): Boolean {
        val displayed = GenUiAndroidRuntime.collectDisplayedComputedKeys(snapshot)
        return displayed.any { it in evalResult.errors }
    }
}

@Composable
private fun GenUiNodeRenderer(
    nodeId: String,
    ctx: GenUiRenderContext,
    depth: Int,
) {
    if (depth > GenUiNativeContract.MAX_DEPTH) return
    val node = ctx.snapshot.nodes[nodeId] ?: return
    val primitive = GenUiPrimitiveType.fromWireName(node.str("type")) ?: return

    when (primitive) {
        GenUiPrimitiveType.CARD -> GenUiCardNode(node, ctx, depth)
        GenUiPrimitiveType.STACK -> GenUiStackNode(node, ctx, depth)
        GenUiPrimitiveType.GRID -> GenUiGridNode(node, ctx, depth)
        GenUiPrimitiveType.TEXT -> GenUiTextNode(node, ctx)
        GenUiPrimitiveType.METRIC -> GenUiMetricNode(node, ctx)
        GenUiPrimitiveType.CHART_BASIC -> GenUiChartBasicNode(node, ctx)
        GenUiPrimitiveType.COMPARE_TABLE -> GenUiCompareTableNode(node, ctx)
        GenUiPrimitiveType.TIMELINE -> GenUiTimelineNode(node, ctx)
        GenUiPrimitiveType.PICKER -> GenUiPickerNode(node, ctx)
        GenUiPrimitiveType.CHECKLIST -> GenUiChecklistNode(node, ctx)
        GenUiPrimitiveType.TOGGLE -> GenUiToggleNode(node, ctx)
        GenUiPrimitiveType.SLIDER -> GenUiSliderNode(node, ctx)
        GenUiPrimitiveType.INPUT -> GenUiInputNode(node, ctx)
        GenUiPrimitiveType.DATE -> GenUiDateNode(node, ctx)
        GenUiPrimitiveType.TABS -> GenUiTabsNode(nodeId, node, ctx, depth)
        GenUiPrimitiveType.ACTION_BAR -> GenUiActionBarNode(node, ctx)
    }
}

@Composable
private fun GenUiCardNode(node: JsonObject, ctx: GenUiRenderContext, depth: Int) {
    val tokens = LocalAmberTokens.current
    val chatTheme = LocalChatTheme.current
    val cardBg = chatTheme.widgetCanvas.takeIf { it.isSpecified } ?: tokens.surface
    val borderColor = chatTheme.surfaceEdge.takeIf { it.isSpecified } ?: tokens.line
    val title = node.str("title")
    val subtitle = node.str("subtitle")
    val children = node.stringList("children")

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = cardBg,
        contentColor = tokens.ink,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!title.isNullOrBlank() || !subtitle.isNullOrBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (!title.isNullOrBlank()) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = tokens.ink,
                        )
                    }
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.ink3,
                        )
                    }
                }
            }
            children.forEach { childId ->
                GenUiNodeRenderer(nodeId = childId, ctx = ctx, depth = depth + 1)
            }
        }
    }
}

@Composable
private fun GenUiStackNode(node: JsonObject, ctx: GenUiRenderContext, depth: Int) {
    val axis = node.str("axis") ?: "vertical"
    val children = node.stringList("children")
    if (axis == "horizontal") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            children.forEach { childId ->
                Box(modifier = Modifier.weight(1f)) {
                    GenUiNodeRenderer(nodeId = childId, ctx = ctx, depth = depth + 1)
                }
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            children.forEach { childId ->
                GenUiNodeRenderer(nodeId = childId, ctx = ctx, depth = depth + 1)
            }
        }
    }
}

@Composable
private fun GenUiGridNode(node: JsonObject, ctx: GenUiRenderContext, depth: Int) {
    val columns = (node.intVal("columns") ?: 2).coerceIn(1, 3)
    val children = node.stringList("children")
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        children.chunked(columns).forEach { rowIds ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowIds.forEach { childId ->
                    Box(modifier = Modifier.weight(1f)) {
                        GenUiNodeRenderer(nodeId = childId, ctx = ctx, depth = depth + 1)
                    }
                }
                repeat(columns - rowIds.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun GenUiTextNode(node: JsonObject, ctx: GenUiRenderContext) {
    val tokens = LocalAmberTokens.current
    val staticText = node.str("text")
    val (boundVal, hasErr) = if (staticText == null) ctx.resolveBind(node.str("bind")) else (null to false)
    val displayText = when {
        staticText != null -> staticText
        hasErr -> GenUiNativeContract.FORMULA_ERROR_DISPLAY_TEXT
        boundVal != null -> formatJsonValue(boundVal, format = node.str("format"), unit = node.str("unit"))
        else -> ""
    }
    if (displayText.isEmpty()) return
    val isMuted = node.str("style") == "muted"
    Text(
        text = displayText,
        style = if (isMuted) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
        color = when {
            hasErr -> MaterialTheme.colorScheme.error
            isMuted -> tokens.ink3
            else -> tokens.ink
        },
    )
}

@Composable
private fun GenUiMetricNode(node: JsonObject, ctx: GenUiRenderContext) {
    val tokens = LocalAmberTokens.current
    val label = node.str("label").orEmpty()
    val unit = node.str("unit")
    val format = node.str("format")
    val (boundVal, hasErr) = ctx.resolveBind(node.str("bind"))
    val valueText = when {
        hasErr -> GenUiNativeContract.FORMULA_ERROR_DISPLAY_TEXT
        boundVal != null -> formatJsonValue(boundVal, format = format, unit = unit)
        else -> "—"
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = tokens.surface2,
        border = BorderStroke(0.5.dp, tokens.line),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (label.isNotEmpty()) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = valueText,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (hasErr) MaterialTheme.colorScheme.error else tokens.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun GenUiChartBasicNode(node: JsonObject, ctx: GenUiRenderContext) {
    val tokens = LocalAmberTokens.current
    val chatTheme = LocalChatTheme.current
    val label = node.str("label")
    val kind = node.str("kind") ?: "bar"
    val (boundVal, hasErr) = ctx.resolveBind(node.str("bind"))
    val points = remember(boundVal) {
        (boundVal as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val x = obj.str("x") ?: obj.str("label") ?: return@mapNotNull null
            val y = obj.doubleVal("y") ?: obj.doubleVal("value") ?: return@mapNotNull null
            if (!y.isFinite()) return@mapNotNull null
            x to y
        }.orEmpty()
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (!label.isNullOrBlank()) {
            Text(text = label, style = MaterialTheme.typography.labelMedium, color = tokens.ink2)
        }
        if (hasErr || points.isEmpty()) {
            Text(
                text = if (hasErr) GenUiNativeContract.FORMULA_ERROR_DISPLAY_TEXT else "暂无图表数据",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.ink3,
            )
            return
        }
        val accent = chatTheme.accent
        val gridLineColor = tokens.line
        val minY = points.minOf { it.second }.coerceAtMost(0.0)
        val maxY = points.maxOf { it.second }.let { if (it <= minY) minY + 1.0 else it }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = tokens.surface2,
            border = BorderStroke(0.5.dp, tokens.line),
        ) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(112.dp),
                ) {
                    val w = size.width
                    val h = size.height
                    drawLine(gridLineColor, Offset(0f, h - 1f), Offset(w, h - 1f), strokeWidth = 1.dp.toPx())
                    if (kind == "line") {
                        val path = Path()
                        val stepX = if (points.size > 1) w / (points.size - 1) else w / 2f
                        points.forEachIndexed { idx, (_, y) ->
                            val px = if (points.size == 1) w / 2f else idx * stepX
                            val norm = ((y - minY) / (maxY - minY)).toFloat().coerceIn(0f, 1f)
                            val py = h - 8.dp.toPx() - norm * (h - 16.dp.toPx())
                            if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
                            drawCircle(color = accent, radius = 3.5.dp.toPx(), center = Offset(px, py))
                        }
                        drawPath(path, color = accent, style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round))
                    } else {
                        val slot = w / points.size
                        val barW = (slot * 0.56f).coerceIn(8.dp.toPx(), 36.dp.toPx())
                        points.forEachIndexed { idx, (_, y) ->
                            val norm = ((y - minY) / (maxY - minY)).toFloat().coerceIn(0.04f, 1f)
                            val barH = norm * (h - 10.dp.toPx())
                            val left = idx * slot + (slot - barW) / 2f
                            drawRoundRect(
                                color = accent,
                                topLeft = Offset(left, h - barH),
                                size = Size(barW, barH),
                                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    points.take(7).forEach { (x, y) ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                            Text(
                                text = formatCompactNumber(y),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = tokens.ink2,
                                maxLines = 1,
                            )
                            Text(
                                text = x,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = tokens.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GenUiCompareTableNode(node: JsonObject, ctx: GenUiRenderContext) {
    val tokens = LocalAmberTokens.current
    val label = node.str("label")
    val (boundVal, hasErr) = ctx.resolveBind(node.str("bind"))
    val tableObj = boundVal as? JsonObject
    val columns = remember(tableObj) {
        (tableObj?.get("columns") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
    }
    val rows = remember(tableObj) {
        (tableObj?.get("rows") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!label.isNullOrBlank()) {
            Text(text = label, style = MaterialTheme.typography.labelMedium, color = tokens.ink2)
        }
        if (hasErr || columns.isEmpty()) {
            Text(
                text = if (hasErr) GenUiNativeContract.FORMULA_ERROR_DISPLAY_TEXT else "暂无对比数据",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.ink3,
            )
            return
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = tokens.surface2,
            border = BorderStroke(0.5.dp, tokens.line),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
            ) {
                Row(
                    modifier = Modifier
                        .background(tokens.line.copy(alpha = 0.25f))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    columns.forEach { col ->
                        Text(
                            text = col,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = tokens.ink,
                            modifier = Modifier.widthIn(min = 76.dp, max = 148.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                rows.forEachIndexed { idx, rowObj ->
                    if (idx > 0) HorizontalDivider(thickness = 0.5.dp, color = tokens.line)
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        columns.forEach { col ->
                            val cellVal = rowObj[col]?.let { formatJsonValue(it, null, null) } ?: "—"
                            Text(
                                text = cellVal,
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.ink2,
                                modifier = Modifier.widthIn(min = 76.dp, max = 148.dp),
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GenUiTimelineNode(node: JsonObject, ctx: GenUiRenderContext) {
    val tokens = LocalAmberTokens.current
    val chatTheme = LocalChatTheme.current
    val label = node.str("label")
    val (boundVal, hasErr) = ctx.resolveBind(node.str("bind"))
    val items = remember(boundVal) {
        (boundVal as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!label.isNullOrBlank()) {
            Text(text = label, style = MaterialTheme.typography.labelMedium, color = tokens.ink2)
        }
        if (hasErr || items.isEmpty()) {
            Text(
                text = if (hasErr) GenUiNativeContract.FORMULA_ERROR_DISPLAY_TEXT else "暂无时间轴项",
                style = MaterialTheme.typography.bodySmall,
                color = tokens.ink3,
            )
            return
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items.forEach { item ->
                val title = item.str("title").orEmpty()
                val startAt = item.str("start_at").orEmpty()
                val endAt = item.str("end_at").orEmpty()
                val allDay = (item["all_day"] as? JsonPrimitive)?.booleanOrNull == true
                val source = item.str("source")
                val timeLabel = when {
                    allDay -> "全天"
                    endAt.isNotEmpty() && endAt != startAt -> "$startAt – $endAt"
                    else -> startAt
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(chatTheme.accent),
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = tokens.ink,
                        )
                        val meta = listOfNotNull(timeLabel.takeIf { it.isNotEmpty() }, source?.takeIf { it.isNotEmpty() })
                            .joinToString(" · ")
                        if (meta.isNotEmpty()) {
                            Text(text = meta, style = MaterialTheme.typography.labelSmall, color = tokens.ink3)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GenUiPickerNode(node: JsonObject, ctx: GenUiRenderContext) {
    val tokens = LocalAmberTokens.current
    val chatTheme = LocalChatTheme.current
    val label = node.str("label")
    val bind = node.str("bind") ?: return
    val dataKey = bind.removePrefix("/data/")
    val selectedId = (ctx.data[dataKey] as? JsonPrimitive)?.contentOrNull
    val options = remember(node) { node.optionItems() }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!label.isNullOrBlank()) {
            Text(text = label, style = MaterialTheme.typography.labelMedium, color = tokens.ink2)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { opt ->
                val selected = opt.id == selectedId
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { ctx.onUpdateData(dataKey, JsonPrimitive(opt.id)) },
                    shape = RoundedCornerShape(12.dp),
                    color = if (selected) chatTheme.accentSoft else tokens.surface2,
                    border = BorderStroke(
                        width = if (selected) 1.5.dp else 0.75.dp,
                        color = if (selected) chatTheme.accent else tokens.line,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = opt.label,
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = if (selected) chatTheme.accent else tokens.ink,
                            )
                            if (selected) {
                                Icon(
                                    imageVector = Lucide.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(13.dp),
                                    tint = chatTheme.accent,
                                )
                            }
                        }
                        if (!opt.detail.isNullOrBlank()) {
                            Text(
                                text = opt.detail,
                                style = MaterialTheme.typography.labelSmall,
                                color = tokens.ink3,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GenUiChecklistNode(node: JsonObject, ctx: GenUiRenderContext) {
    val context = LocalContext.current
    val tokens = LocalAmberTokens.current
    val chatTheme = LocalChatTheme.current
    val label = node.str("label")
    val bind = node.str("bind") ?: return
    val dataKey = bind.removePrefix("/data/")
    val selectedIds = remember(ctx.data[dataKey]) {
        (ctx.data[dataKey] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.toSet()
            .orEmpty()
    }
    val options = remember(node) { node.optionItems() }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!label.isNullOrBlank()) {
            Text(text = label, style = MaterialTheme.typography.labelMedium, color = tokens.ink2)
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { opt ->
                val checked = opt.id in selectedIds
                val toggleItem = {
                    val next = LinkedHashSet(selectedIds)
                    if (checked) next.remove(opt.id) else next.add(opt.id)
                    ctx.onUpdateData(dataKey, JsonArray(next.map(::JsonPrimitive)))
                }
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { toggleItem() },
                    shape = RoundedCornerShape(10.dp),
                    color = if (checked) chatTheme.accentSoft.copy(alpha = 0.55f) else tokens.surface2,
                    border = BorderStroke(0.5.dp, if (checked) chatTheme.accent else tokens.line),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { toggleItem() })
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = opt.label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = tokens.ink,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!opt.detail.isNullOrBlank()) {
                                Text(
                                    text = opt.detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tokens.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (!opt.url.isNullOrBlank() &&
                            (opt.url.startsWith("https://") || opt.url.startsWith("http://"))
                        ) {
                            IconButton(
                                onClick = { context.openUrl(opt.url) },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    imageVector = Lucide.ExternalLink,
                                    contentDescription = "打开链接",
                                    modifier = Modifier.size(14.dp),
                                    tint = tokens.ink3,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GenUiToggleNode(node: JsonObject, ctx: GenUiRenderContext) {
    val tokens = LocalAmberTokens.current
    val label = node.str("label") ?: node.str("title") ?: ""
    val bind = node.str("bind") ?: return
    val dataKey = bind.removePrefix("/data/")
    val checked = (ctx.data[dataKey] as? JsonPrimitive)?.booleanOrNull ?: false
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = tokens.ink,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = checked,
            onCheckedChange = { ctx.onUpdateData(dataKey, JsonPrimitive(it)) },
        )
    }
}

@Composable
private fun GenUiSliderNode(node: JsonObject, ctx: GenUiRenderContext) {
    val tokens = LocalAmberTokens.current
    val label = node.str("label").orEmpty()
    val unit = node.str("unit").orEmpty()
    val bind = node.str("bind") ?: return
    val dataKey = bind.removePrefix("/data/")
    val minVal = node.doubleVal("min") ?: 0.0
    val maxVal = node.doubleVal("max") ?: 100.0
    val stepVal = node.doubleVal("step")?.takeIf { it > 0.0 }
    val currentVal = ((ctx.data[dataKey] as? JsonPrimitive)?.doubleOrNull ?: minVal).coerceIn(minVal, maxVal)
    val stepsCount = remember(minVal, maxVal, stepVal) {
        if (stepVal == null) {
            0
        } else {
            val intervals = round((maxVal - minVal) / stepVal).toInt()
            if (intervals in 2..200) intervals - 1 else 0
        }
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = label, style = MaterialTheme.typography.labelMedium, color = tokens.ink2)
            Text(
                text = formatCompactNumber(currentVal) + if (unit.isNotEmpty()) " $unit" else "",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = tokens.ink,
            )
        }
        Slider(
            value = currentVal.toFloat(),
            onValueChange = { raw ->
                val snapped = if (stepVal != null) {
                    val steps = round((raw.toDouble() - minVal) / stepVal)
                    (minVal + steps * stepVal).coerceIn(minVal, maxVal)
                } else {
                    raw.toDouble().coerceIn(minVal, maxVal)
                }
                val integral = snapped.toLong()
                val jsonVal = if (abs(integral.toDouble() - snapped) < 1e-9) {
                    JsonPrimitive(integral)
                } else {
                    JsonPrimitive(snapped)
                }
                ctx.onUpdateData(dataKey, jsonVal)
            },
            valueRange = minVal.toFloat()..maxVal.toFloat(),
            steps = stepsCount,
        )
    }
}

@Composable
private fun GenUiInputNode(node: JsonObject, ctx: GenUiRenderContext) {
    val label = node.str("label")
    val placeholder = node.str("placeholder")
    val maxLength = node.intVal("maxLength")?.coerceIn(1, 2_000)
    val bind = node.str("bind") ?: return
    val dataKey = bind.removePrefix("/data/")
    val value = (ctx.data[dataKey] as? JsonPrimitive)?.contentOrNull.orEmpty()

    OutlinedTextField(
        value = value,
        onValueChange = { next ->
            val capped = if (maxLength != null) next.take(maxLength) else next
            ctx.onUpdateData(dataKey, JsonPrimitive(capped))
        },
        modifier = Modifier.fillMaxWidth(),
        label = label?.let { { Text(it) } },
        placeholder = placeholder?.let { { Text(it) } },
        singleLine = (maxLength ?: 120) <= 120,
    )
}

@Composable
private fun GenUiDateNode(node: JsonObject, ctx: GenUiRenderContext) {
    val context = LocalContext.current
    val tokens = LocalAmberTokens.current
    val label = node.str("label") ?: "日期"
    val bind = node.str("bind") ?: return
    val dataKey = bind.removePrefix("/data/")
    val currentIso = (ctx.data[dataKey] as? JsonPrimitive)?.contentOrNull.orEmpty()

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = currentIso,
            onValueChange = { next -> ctx.onUpdateData(dataKey, JsonPrimitive(next.take(10))) },
            modifier = Modifier.weight(1f),
            label = { Text(label) },
            placeholder = { Text("YYYY-MM-DD") },
            singleLine = true,
        )
        Surface(
            onClick = {
                val seed = runCatching { LocalDate.parse(currentIso) }.getOrElse { LocalDate.now() }
                DatePickerDialog(
                    context,
                    { _, year, month, day ->
                        val formatted = String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, day)
                        ctx.onUpdateData(dataKey, JsonPrimitive(formatted))
                    },
                    seed.year,
                    seed.monthValue - 1,
                    seed.dayOfMonth,
                ).show()
            },
            shape = RoundedCornerShape(10.dp),
            color = tokens.surface2,
            border = BorderStroke(0.75.dp, tokens.line),
        ) {
            Box(modifier = Modifier.padding(12.dp)) {
                Icon(
                    imageVector = Lucide.Calendar,
                    contentDescription = "选择日期",
                    modifier = Modifier.size(18.dp),
                    tint = tokens.ink2,
                )
            }
        }
    }
}

@Composable
private fun GenUiTabsNode(
    nodeId: String,
    node: JsonObject,
    ctx: GenUiRenderContext,
    depth: Int,
) {
    val tokens = LocalAmberTokens.current
    val chatTheme = LocalChatTheme.current
    val optionalBind = node.str("bind")
    val tabs = remember(node) {
        (node["tabs"] as? JsonArray)?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            val label = obj.str("label") ?: return@mapNotNull null
            val child = obj.str("child") ?: return@mapNotNull null
            Triple(id, label, child)
        }.orEmpty()
    }
    if (tabs.isEmpty()) return
    val boundTabId = optionalBind
        ?.takeIf { it.startsWith("/data/") }
        ?.let { (ctx.data[it.removePrefix("/data/")] as? JsonPrimitive)?.contentOrNull }
    val selectedTabId = ctx.tabSelections[nodeId]
        ?: boundTabId?.takeIf { id -> tabs.any { it.first == id } }
        ?: tabs.first().first
    val selectedChild = tabs.firstOrNull { it.first == selectedTabId }?.third ?: tabs.first().third

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(tokens.surface2)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEach { (tabId, tabLabel, _) ->
                val selected = tabId == selectedTabId
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { ctx.onSelectTab(nodeId, tabId, optionalBind) },
                    shape = RoundedCornerShape(8.dp),
                    color = if (selected) tokens.surface else Color.Transparent,
                    shadowElevation = 0.dp,
                ) {
                    Text(
                        text = tabLabel,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (selected) chatTheme.accent else tokens.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .padding(horizontal = 8.dp, vertical = 7.dp),
                    )
                }
            }
        }
        GenUiNodeRenderer(nodeId = selectedChild, ctx = ctx, depth = depth + 1)
    }
}

@Composable
private fun GenUiActionBarNode(node: JsonObject, ctx: GenUiRenderContext) {
    val tokens = LocalAmberTokens.current
    val chatTheme = LocalChatTheme.current
    val action = node.str("action") ?: return
    val label = node.str("label") ?: "确认"
    val fields = remember(node) { node.stringList("fields") }
    val hasFormulaError = ctx.hasDisplayedFormulaError()

    when (action) {
        "reset" -> {
            OutlinedButton(
                onClick = { ctx.onAction("reset", label, emptyList()) },
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(0.75.dp, tokens.line),
            ) {
                Icon(
                    imageVector = Lucide.RotateCcw,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(text = label, style = MaterialTheme.typography.labelLarge)
            }
        }
        "submit", "ask" -> {
            val locked = action == "submit" && ctx.isSubmitLocked
            val enabled = !locked && !hasFormulaError
            Button(
                onClick = { ctx.onAction(action, label, fields) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = chatTheme.accent,
                    contentColor = Color.White,
                ),
            ) {
                if (locked) {
                    Icon(
                        imageVector = Lucide.Check,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = "已提交 · $label", style = MaterialTheme.typography.labelLarge)
                } else {
                    Text(text = label, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

private data class GenUiOptionItem(
    val id: String,
    val label: String,
    val detail: String?,
    val url: String?,
)

private fun JsonObject.optionItems(): List<GenUiOptionItem> =
    (this["options"] as? JsonArray)?.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val id = obj.str("id") ?: return@mapNotNull null
        val label = obj.str("label") ?: return@mapNotNull null
        GenUiOptionItem(
            id = id,
            label = label,
            detail = obj.str("detail"),
            url = obj.str("url"),
        )
    }.orEmpty()

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.intVal(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.doubleVal(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull

private fun JsonObject.stringList(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

private fun formatJsonValue(value: JsonElement, format: String?, unit: String?): String {
    val base = when (value) {
        is JsonPrimitive -> {
            if (value.isString) {
                value.content
            } else if (value.booleanOrNull != null) {
                if (value.booleanOrNull == true) "是" else "否"
            } else {
                val num = value.doubleOrNull
                if (num != null && num.isFinite()) {
                    when (format?.lowercase()) {
                        "percent" -> "${formatCompactNumber(num * 100.0)}%"
                        "currency" -> "¥${formatCompactNumber(num)}"
                        else -> formatCompactNumber(num)
                    }
                } else {
                    value.content
                }
            }
        }
        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("、")
        is JsonObject -> value.toString()
    }
    return if (!unit.isNullOrBlank() && format?.lowercase() != "percent") "$base $unit" else base
}

private fun formatCompactNumber(value: Double): String {
    val integral = value.toLong()
    return if (abs(integral.toDouble() - value) < 1e-9) {
        integral.toString()
    } else {
        String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
    }
}
