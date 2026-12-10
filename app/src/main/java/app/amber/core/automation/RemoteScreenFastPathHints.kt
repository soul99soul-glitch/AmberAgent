package app.amber.core.automation

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/** Request-scoped virtual-screen hints from the cross-device mailbox. */
internal data class RemoteScreenFastPathHints(
    val maxNodes: Int? = null,
    val treeTimeoutMs: Long? = null,
    val lightweightTree: Boolean? = null,
    val actionWaitMs: Long? = null,
    val reuseChangedSnapshot: Boolean? = null,
) : AbstractCoroutineContextElement(Key) {
    fun nodeBudget(defaultMaxNodes: Int): Int {
        val max = minOf(maxNodes ?: defaultMaxNodes, defaultMaxNodes)
        return if (lightweightTree == true) minOf(max, ScreenAccelerationPolicy.LIGHTWEIGHT_NODE_BUDGET) else max
    }

    companion object Key : CoroutineContext.Key<RemoteScreenFastPathHints> {
        fun from(args: JsonObject): RemoteScreenFastPathHints {
            fun number(key: String) = (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            fun flag(key: String) = (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            return RemoteScreenFastPathHints(
                maxNodes = number("maxNodes")?.takeIf { it in 1..Int.MAX_VALUE }?.toInt(),
                treeTimeoutMs = number("treeTimeoutMs")?.takeIf { it > 0 }?.coerceAtMost(ScreenAccelerationPolicy.TREE_READ_HARD_TIMEOUT_MS),
                lightweightTree = flag("lightweightTree"),
                actionWaitMs = number("actionWaitMs")?.takeIf { it >= 0 }?.coerceAtMost(ScreenActionTier.APP_SWITCH.maxSettleMs),
                reuseChangedSnapshot = flag("reuseChangedSnapshot"),
            )
        }
    }
}
