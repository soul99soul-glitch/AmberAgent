package app.amber.feature.ui.pages.chat

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.animateDecay
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import app.amber.core.model.Conversation
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.roundToInt
import kotlin.uuid.Uuid
import kotlinx.coroutines.launch

@Immutable
data class SendStageIntent(
    val host: String, // "local" | "cloud"
    val conversationId: String,
    val sendRevision: Long,
    val messageId: Uuid,
)

@Stable
class ChatSendStageState {
    private var _pendingIntent by mutableStateOf<SendStageIntent?>(null)
    internal var admittingMessageId: Uuid? by mutableStateOf(null)
        private set
    internal var releasedMessageId: Uuid? by mutableStateOf(null)
        private set
    private var _activeIntent by mutableStateOf<SendStageIntent?>(null)
    private var _stagedMessageKey by mutableStateOf<Any?>(null)
    private var _isActive by mutableStateOf(false)
    private var _spacerPxFloat by mutableFloatStateOf(0f)

    private var _viewportHeightPx: Int = 0
    private var _turnHeightPx: Int = 0
    private var _stagedItemSizePx: Int = 0
    private var _hasMeasuredTurn: Boolean = false
    private var _initialScrollPending: Boolean = false

    internal var spacerFlingGeneration: Int = 0
        private set

    val isActive: Boolean
        get() = _isActive

    internal val pendingIntent: SendStageIntent?
        get() = _pendingIntent

    internal val activeIntent: SendStageIntent?
        get() = _activeIntent

    internal val stagedMessageKey: Any?
        get() = _stagedMessageKey

    internal val spacerPx: Int
        get() = _spacerPxFloat.roundToInt()

    internal val spacerPxFloat: Float
        get() = _spacerPxFloat

    internal val viewportHeightPx: Int
        get() = _viewportHeightPx

    internal val turnHeightPx: Int
        get() = _turnHeightPx

    internal val stagedItemSizePx: Int
        get() = _stagedItemSizePx

    internal val isPending: Boolean
        get() = _pendingIntent != null

    internal fun cancelSpacerFling() {
        spacerFlingGeneration++
    }

    internal fun beginLocalAdmission(messageId: Uuid) {
        admittingMessageId = messageId
    }

    internal fun endLocalAdmission(messageId: Uuid) {
        if (admittingMessageId == messageId) admittingMessageId = null
    }

    fun onSubmitAccepted(intent: SendStageIntent) {
        cancelSpacerFling()
        releasedMessageId = null
        _isActive = false
        _activeIntent = null
        _stagedMessageKey = null
        _initialScrollPending = false
        _hasMeasuredTurn = false
        _turnHeightPx = 0
        _stagedItemSizePx = 0
        _spacerPxFloat = 0f
        _pendingIntent = intent
    }

    fun onUserNodeAppeared(messageKey: Any) {
        val pending = _pendingIntent ?: return
        _pendingIntent = null
        _activeIntent = pending
        _stagedMessageKey = messageKey
        _hasMeasuredTurn = false
        _turnHeightPx = 0
        _stagedItemSizePx = 0
        _initialScrollPending = true
        _isActive = true
    }

    fun onUserDrag() {
        (admittingMessageId ?: _pendingIntent?.messageId)?.let { releasedMessageId = it }
        admittingMessageId = null
        _pendingIntent = null
        _activeIntent = null
        _stagedMessageKey = null
        _initialScrollPending = false
        _isActive = false
        // Preserve _spacerPxFloat on drag exit so bottom padding never collapses in a single
        // jump; downward drag/fling continuously consumes the remainder via consumeSpacerOnScroll(),
        // and reset() / onSubmitAccepted() clear it on conversation switch or next send.
    }

    internal fun consumeSpacerOnScroll(deltaY: Float): Float {
        if (deltaY <= 0f || _spacerPxFloat <= 0f) return 0f
        if (_isActive || _pendingIntent != null || admittingMessageId != null) {
            // Synchronously exit staging before mutating spacer so a same-frame
            // ChatSendStageLayoutNode.measure() pass cannot overwrite spacer back to H - T.
            onUserDrag()
        }
        val current = _spacerPxFloat
        val consumed = minOf(deltaY, current)
        val remaining = current - consumed
        _spacerPxFloat = if (remaining <= SPACER_EPSILON_PX) 0f else remaining
        return consumed
    }

    fun reset() {
        cancelSpacerFling()
        admittingMessageId = null
        releasedMessageId = null
        _pendingIntent = null
        _activeIntent = null
        _stagedMessageKey = null
        _initialScrollPending = false
        _isActive = false
        _hasMeasuredTurn = false
        _turnHeightPx = 0
        _stagedItemSizePx = 0
        _spacerPxFloat = 0f
    }

    internal fun consumeInitialScroll(): Boolean {
        if (!_isActive || !_initialScrollPending) return false
        _initialScrollPending = false
        return true
    }

    internal fun updateViewportHeight(viewportHeightPx: Int): Int {
        val clamped = viewportHeightPx.coerceAtLeast(0)
        _viewportHeightPx = clamped
        if (_isActive && _hasMeasuredTurn) {
            reconcileSpacerLocked()
        }
        return spacerPx
    }

    internal fun updateTurnHeight(
        turnHeightPx: Int,
        stagedItemSizePx: Int? = null,
    ): Int {
        if (!_isActive) return spacerPx
        _turnHeightPx = turnHeightPx.coerceAtLeast(0)
        if (stagedItemSizePx != null && stagedItemSizePx > 0) {
            _stagedItemSizePx = stagedItemSizePx
        }
        _hasMeasuredTurn = true
        reconcileSpacerLocked()
        return spacerPx
    }

    internal fun onTurnExceededViewport() {
        if (!_isActive) return
        // Keep the stage active and preserve _stagedMessageKey so transient small viewports
        // (e.g., soft keyboard still dismissing right after send) cannot permanently kill
        // staging. Clear _hasMeasuredTurn so a stale smaller height is not reused until the
        // next visible measurement succeeds; only onUserDrag() / reset() / new submit exits.
        _hasMeasuredTurn = false
        if (_spacerPxFloat != 0f) {
            _spacerPxFloat = 0f
        }
    }

    private fun reconcileSpacerLocked() {
        val next = computeSendStageSpacerPx(
            viewportHeightPx = _viewportHeightPx,
            turnHeightPx = _turnHeightPx,
        ).toFloat()
        if (_spacerPxFloat != next) {
            _spacerPxFloat = next
        }
    }
}

private const val SPACER_EPSILON_PX = 0.001f

internal fun createChatTimelineNestedScrollConnection(
    sendStage: ChatSendStageState?,
    keyboardController: SoftwareKeyboardController?,
    imeBottomPx: () -> Int,
    flingDecay: DecayAnimationSpec<Float>,
): NestedScrollConnection = object : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source == NestedScrollSource.UserInput) {
            sendStage?.cancelSpacerFling()
            if (available.y > 0f && imeBottomPx() > 0) {
                keyboardController?.hide()
            }
        }
        if (available.y > 0f && sendStage != null) {
            val consumed = sendStage.consumeSpacerOnScroll(available.y)
            if (consumed > 0f) {
                return Offset(0f, consumed)
            }
        }
        return Offset.Zero
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        if (available.y <= 0f || sendStage == null || sendStage.spacerPxFloat <= 0f) {
            return Velocity.Zero
        }
        val flingGeneration = sendStage.spacerFlingGeneration
        var lastValue = 0f
        var velocityLeft = available.y
        AnimationState(
            initialValue = 0f,
            initialVelocity = available.y,
        ).animateDecay(flingDecay) {
            if (sendStage.spacerFlingGeneration != flingGeneration) {
                cancelAnimation()
                return@animateDecay
            }
            val delta = value - lastValue
            lastValue = value
            velocityLeft = velocity
            if (delta > 0f) {
                val stepConsumed = sendStage.consumeSpacerOnScroll(delta)
                if (stepConsumed < delta - 0.5f || sendStage.spacerPxFloat <= 0f) {
                    cancelAnimation()
                }
            }
        }
        return Velocity(0f, available.y - velocityLeft)
    }
}

internal val LocalChatSendStage = compositionLocalOf<ChatSendStageState?> { null }

internal fun computeSendStageSpacerPx(
    viewportHeightPx: Int,
    turnHeightPx: Int,
): Int {
    val h = viewportHeightPx.coerceAtLeast(0)
    val t = turnHeightPx.coerceAtLeast(0)
    return (h - t).coerceAtLeast(0)
}

internal fun matchesStagedMessageKey(itemKey: Any, stagedMessageKey: Any): Boolean {
    if (itemKey == stagedMessageKey) return true
    val prefix = "$stagedMessageKey:"
    return itemKey is String && itemKey.startsWith(prefix)
}

internal sealed interface TurnHeightMeasurement {
    data class Measured(
        val heightPx: Int,
        val stagedItemSizePx: Int? = null,
    ) : TurnHeightMeasurement
    data object Overflowed : TurnHeightMeasurement
    data object NotFound : TurnHeightMeasurement
}

internal fun measureTurnHeight(
    visibleItems: List<LazyListItemInfo>,
    firstVisibleItemIndex: Int,
    stagedMessageKey: Any?,
    stagedLazyTopIndex: Int?,
    viewportHeightPx: Int = 0,
    currentSpacerPx: Int = 0,
    lastStagedItemSizePx: Int = 0,
): TurnHeightMeasurement {
    if (stagedMessageKey == null || visibleItems.isEmpty()) {
        return TurnHeightMeasurement.NotFound
    }
    val bottomAnchorItem = visibleItems.firstOrNull { it.index == 0 }
        ?: return TurnHeightMeasurement.NotFound
    val bottomAnchorOffset = bottomAnchorItem.offset
    val stagedTopItem = visibleItems
        .filter { matchesStagedMessageKey(it.key, stagedMessageKey) }
        .maxByOrNull { it.index }
    if (stagedTopItem != null) {
        val turnHeightPx = (stagedTopItem.offset + stagedTopItem.size - bottomAnchorOffset)
            .coerceAtLeast(0)
        return TurnHeightMeasurement.Measured(
            heightPx = turnHeightPx,
            stagedItemSizePx = stagedTopItem.size,
        )
    }
    val highestVisibleItem = visibleItems.maxByOrNull { it.index } ?: return TurnHeightMeasurement.NotFound
    if (firstVisibleItemIndex == 0 && stagedLazyTopIndex != null && stagedLazyTopIndex > highestVisibleItem.index) {
        val visibleSubTurnHeightPx = (highestVisibleItem.offset + highestVisibleItem.size - bottomAnchorOffset)
            .coerceAtLeast(0)
        // If currentSpacerPx > 0, a large single-frame chunk below the staged user message can
        // temporarily clip the user message above (H - spacer) even though total T < H.
        // Shrink the spacer using the observed sub-turn height + cached staged user height
        // before declaring true viewport overflow.
        if (currentSpacerPx > 0 && viewportHeightPx > 0) {
            val estimatedTurnHeightPx = visibleSubTurnHeightPx + lastStagedItemSizePx.coerceAtLeast(0)
            if (estimatedTurnHeightPx < viewportHeightPx) {
                return TurnHeightMeasurement.Measured(heightPx = estimatedTurnHeightPx)
            }
        }
        return TurnHeightMeasurement.Overflowed
    }
    return TurnHeightMeasurement.NotFound
}

internal fun findStagedLazyTopIndex(
    conversation: Conversation,
    timelinePlan: ChatTimelinePlan,
    stagedMessageKey: Any?,
): Int? {
    val key = stagedMessageKey ?: return null
    val messageIndex = conversation.messageNodes.indexOfLast { it.id == key }
    if (messageIndex < 0) return null
    return timelinePlan.lazyItemMessageIndexes
        .lastIndexOf(messageIndex)
        .takeIf { it >= 0 }
}

/**
 * Dynamic bottom content padding for the reverseLayout timeline. Reading
 * [ChatSendStageState.spacerPx] inside [calculateBottomPadding] keeps spacer
 * updates strictly inside LazyColumn's measure pass with zero recomposition.
 */
internal class SendStageContentPaddingValues(
    private val start: Dp,
    private val top: Dp,
    private val end: Dp,
    private val baseBottom: Dp,
    private val density: Density,
    private val sendStage: ChatSendStageState?,
    private val bottomClearancePx: () -> Int = { 0 },
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp =
        if (layoutDirection == LayoutDirection.Ltr) start else end

    override fun calculateTopPadding(): Dp = top

    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp =
        if (layoutDirection == LayoutDirection.Ltr) end else start

    override fun calculateBottomPadding(): Dp {
        val clearancePx = bottomClearancePx().coerceAtLeast(0)
        val extraPx = sendStage?.spacerPxFloat ?: 0f
        val totalExtraPx = clearancePx.toFloat() + extraPx.coerceAtLeast(0f)
        if (totalExtraPx <= 0f) return baseBottom
        val extraDp = with(density) { totalExtraPx.toDp() }
        return baseBottom + extraDp
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SendStageContentPaddingValues) return false
        return start == other.start &&
            top == other.top &&
            end == other.end &&
            baseBottom == other.baseBottom &&
            density == other.density &&
            sendStage === other.sendStage &&
            bottomClearancePx === other.bottomClearancePx
    }

    override fun hashCode(): Int {
        var result = start.hashCode()
        result = 31 * result + top.hashCode()
        result = 31 * result + end.hashCode()
        result = 31 * result + baseBottom.hashCode()
        result = 31 * result + density.hashCode()
        result = 31 * result + System.identityHashCode(sendStage)
        result = 31 * result + System.identityHashCode(bottomClearancePx)
        return result
    }
}

internal fun Modifier.chatSendStageLayout(
    listState: LazyListState,
    sendStage: ChatSendStageState?,
    topPaddingPx: Int,
    baseBottomPaddingPx: Int,
    stagedLazyTopIndex: Int?,
    bottomClearancePx: () -> Int = { 0 },
): Modifier = if (sendStage == null) {
    this
} else {
    this then ChatSendStageLayoutElement(
        listState = listState,
        sendStage = sendStage,
        topPaddingPx = topPaddingPx,
        baseBottomPaddingPx = baseBottomPaddingPx,
        stagedLazyTopIndex = stagedLazyTopIndex,
        bottomClearancePx = bottomClearancePx,
    )
}

private data class ChatSendStageLayoutElement(
    val listState: LazyListState,
    val sendStage: ChatSendStageState,
    val topPaddingPx: Int,
    val baseBottomPaddingPx: Int,
    val stagedLazyTopIndex: Int?,
    val bottomClearancePx: () -> Int,
) : ModifierNodeElement<ChatSendStageLayoutNode>() {
    override fun create() = ChatSendStageLayoutNode(
        listState = listState,
        sendStage = sendStage,
        topPaddingPx = topPaddingPx,
        baseBottomPaddingPx = baseBottomPaddingPx,
        stagedLazyTopIndex = stagedLazyTopIndex,
        bottomClearancePx = bottomClearancePx,
    )

    override fun update(node: ChatSendStageLayoutNode) {
        node.listState = listState
        node.sendStage = sendStage
        node.topPaddingPx = topPaddingPx
        node.baseBottomPaddingPx = baseBottomPaddingPx
        node.stagedLazyTopIndex = stagedLazyTopIndex
        node.bottomClearancePx = bottomClearancePx
    }
}

private class ChatSendStageLayoutNode(
    var listState: LazyListState,
    var sendStage: ChatSendStageState,
    var topPaddingPx: Int,
    var baseBottomPaddingPx: Int,
    var stagedLazyTopIndex: Int?,
    var bottomClearancePx: () -> Int,
) : Modifier.Node(), LayoutModifierNode {
    override fun onAttach() {
        coroutineScope.launch {
            snapshotFlow {
                val stage = sendStage
                if (!stage.isActive) return@snapshotFlow null
                val layoutInfo = listState.layoutInfo
                measureTurnHeight(
                    visibleItems = layoutInfo.visibleItemsInfo,
                    firstVisibleItemIndex = listState.firstVisibleItemIndex,
                    stagedMessageKey = stage.stagedMessageKey,
                    stagedLazyTopIndex = stagedLazyTopIndex,
                    viewportHeightPx = stage.viewportHeightPx,
                    currentSpacerPx = stage.spacerPx,
                    lastStagedItemSizePx = stage.stagedItemSizePx,
                )
            }
                .distinctUntilChanged()
                .collect { measurement ->
                    when (measurement) {
                        is TurnHeightMeasurement.Measured ->
                            sendStage.updateTurnHeight(measurement.heightPx, measurement.stagedItemSizePx)
                        TurnHeightMeasurement.Overflowed -> sendStage.onTurnExceededViewport()
                        TurnHeightMeasurement.NotFound, null -> Unit
                    }
                }
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val clearancePx = bottomClearancePx().coerceAtLeast(0)
        // Pre-measure: update readable viewport height H so IME inset animation frames
        // resize the spacer synchronously in the exact same LazyColumn measure pass.
        if (constraints.hasBoundedHeight) {
            val readableHeightPx = (constraints.maxHeight - topPaddingPx - baseBottomPaddingPx - clearancePx)
                .coerceAtLeast(0)
            sendStage.updateViewportHeight(readableHeightPx)
        }
        val placeable = measurable.measure(constraints)
        if (!constraints.hasBoundedHeight) {
            val readableHeightPx = (placeable.height - topPaddingPx - baseBottomPaddingPx - clearancePx)
                .coerceAtLeast(0)
            sendStage.updateViewportHeight(readableHeightPx)
        }
        if (sendStage.isActive) {
            // Read layoutInfo outside snapshot observation so wrapping LazyColumn never
            // self-subscribes to the MutableState LazyColumn writes on every measure pass.
            val measurement = Snapshot.withoutReadObservation {
                val layoutInfo = listState.layoutInfo
                measureTurnHeight(
                    visibleItems = layoutInfo.visibleItemsInfo,
                    firstVisibleItemIndex = listState.firstVisibleItemIndex,
                    stagedMessageKey = sendStage.stagedMessageKey,
                    stagedLazyTopIndex = stagedLazyTopIndex,
                    viewportHeightPx = sendStage.viewportHeightPx,
                    currentSpacerPx = sendStage.spacerPx,
                    lastStagedItemSizePx = sendStage.stagedItemSizePx,
                )
            }
            when (measurement) {
                is TurnHeightMeasurement.Measured ->
                    sendStage.updateTurnHeight(measurement.heightPx, measurement.stagedItemSizePx)
                TurnHeightMeasurement.Overflowed -> sendStage.onTurnExceededViewport()
                TurnHeightMeasurement.NotFound -> Unit
            }
        }
        return layout(placeable.width, placeable.height) {
            placeable.place(0, 0)
        }
    }
}
