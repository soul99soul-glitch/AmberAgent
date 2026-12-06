package app.amber.feature.ui.components.richtext

/**
 * L4-private appearance clock for the streaming live suffix.
 *
 * Layer contract: this class consumes nothing beyond what L4 already receives
 * from L3 — the live suffix text and its source offset. It observes its own
 * input across frames to learn when each character first became visible, so
 * every character can run a full fade/lift curve anchored to ITS appearance
 * instead of the parse tick that created the batch. Batch anchoring made
 * characters that surfaced late in a tick window start 60-90% of the way
 * through the shared curve — they popped in nearly opaque, which read as
 * "动画缺失". L1/L2/L3 are untouched.
 *
 * Keys are absolute source offsets (suffix source offset + UTF-16 index), so a
 * character keeps its own timeline when a parse tick shrinks the suffix —
 * carried-over characters no longer restart their fade on tick boundaries.
 */
internal class StreamingCharRevealClock {
    private val appearNanos = HashMap<Int, Long>()
    private var pruneFloor = Int.MIN_VALUE

    /**
     * Stamps appear times for not-yet-seen characters of [suffixText] and drops
     * entries already absorbed into settled text. Characters surfacing in the
     * same frame cascade by [staggerNanos] each (capped at [maxCascadeNanos]
     * total) so a chunk that lands in one frame still sweeps in left-to-right.
     * When a catch-up burst exceeds [maxPending] characters, the oldest
     * overflow is stamped as already finished so the reveal never trails far
     * behind the display buffer.
     *
     * [pruneBelowOffset] lets the caller keep stamps for characters that were
     * just promoted into settled text — they are still mid-fade and continue
     * their own curve on the settled side (see applyStreamingCharReveal).
     */
    fun stamp(
        suffixText: String,
        suffixSourceOffset: Int,
        nowNanos: Long,
        fadeNanos: Long,
        staggerNanos: Long,
        maxCascadeNanos: Long,
        maxPending: Int,
        pruneBelowOffset: Int = suffixSourceOffset,
    ) {
        if (suffixSourceOffset < pruneFloor) {
            // Source offset moved backwards: the stream content was replaced
            // (regenerate / branch switch). Old stamps are meaningless.
            appearNanos.clear()
        }
        if (suffixSourceOffset > pruneFloor) {
            appearNanos.keys.removeAll { it < minOf(pruneBelowOffset, suffixSourceOffset) }
        }
        pruneFloor = suffixSourceOffset

        var newCount = 0
        var i = 0
        while (i < suffixText.length) {
            val codePoint = suffixText.codePointAt(i)
            if (!appearNanos.containsKey(suffixSourceOffset + i)) newCount++
            i += Character.charCount(codePoint)
        }
        if (newCount == 0) return

        val step = if (newCount <= 1) {
            0L
        } else {
            minOf(staggerNanos, maxCascadeNanos / (newCount - 1))
        }
        val overflow = (newCount - maxPending).coerceAtLeast(0)
        var newIndex = 0
        i = 0
        while (i < suffixText.length) {
            val codePoint = suffixText.codePointAt(i)
            val key = suffixSourceOffset + i
            if (!appearNanos.containsKey(key)) {
                appearNanos[key] = if (newIndex < overflow) {
                    nowNanos - fadeNanos
                } else {
                    nowNanos + (newIndex - overflow) * step
                }
                newIndex++
            }
            i += Character.charCount(codePoint)
        }
    }

    /**
     * Progress [0,1] of the character at [absOffset]'s own fade. Characters
     * the clock has never seen render as settled (1f) — only stamped suffix
     * characters animate.
     */
    fun progressAt(absOffset: Int, nowNanos: Long, fadeNanos: Long): Float {
        val appear = appearNanos[absOffset] ?: return 1f
        if (fadeNanos <= 0L) return 1f
        if (nowNanos <= appear) return 0f
        val progress = (nowNanos - appear).toFloat() / fadeNanos.toFloat()
        return if (progress >= 1f) 1f else progress
    }

    /**
     * Returns true if any stamped character in `[startOffset, endOffsetExclusive)`
     * still has `progress < 1f` at [nowNanos].
     */
    fun hasPendingReveal(
        nowNanos: Long,
        fadeNanos: Long,
        startOffset: Int = Int.MIN_VALUE,
        endOffsetExclusive: Int = Int.MAX_VALUE,
    ): Boolean {
        if (fadeNanos <= 0L || appearNanos.isEmpty() || startOffset >= endOffsetExclusive) {
            return false
        }
        val fadeFloat = fadeNanos.toFloat()
        for ((offset, appear) in appearNanos) {
            if (offset < startOffset || offset >= endOffsetExclusive) continue
            if (nowNanos <= appear || (nowNanos - appear).toFloat() / fadeFloat < 1f) {
                return true
            }
        }
        return false
    }
}

/**
 * Tracks the settled-side catch-up range across parse ticks in a [Paragraph].
 *
 * Captures the previous non-empty inline live suffix's source offset so that
 * even when the final promotion and `liveSuffix` clearing (`sourceOffset -> 0`)
 * happen on the exact same frame, promoted characters keep their exact clock
 * keys and finish fading smoothly.
 */
internal class SettledRevealCatchupState(
    initialStaticLength: Int,
) {
    private var prevStaticLength: Int = initialStaticLength
    private var prevLiveSuffixSourceOffset: Int = -1

    var start: Int = initialStaticLength
        private set
    var suffixOffset: Int = -1
        private set

    fun isActive(staticLength: Int): Boolean =
        suffixOffset >= 0 && start in 0 until staticLength

    fun hasPendingReveal(
        staticLength: Int,
        clock: StreamingCharRevealClock,
        nowNanos: Long,
        fadeNanos: Long,
    ): Boolean {
        if (!isActive(staticLength)) return false
        val length = staticLength - start
        return clock.hasPendingReveal(
            nowNanos = nowNanos,
            fadeNanos = fadeNanos,
            startOffset = suffixOffset,
            endOffsetExclusive = suffixOffset + length,
        )
    }

    fun sync(
        staticLength: Int,
        hasInlineLiveSuffix: Boolean,
        liveSuffixSourceOffset: Int,
        clock: StreamingCharRevealClock,
        nowNanos: Long,
        fadeNanos: Long,
    ) {
        if (staticLength > prevStaticLength) {
            val promotedLength = staticLength - prevStaticLength
            val promotedOffset = when {
                prevLiveSuffixSourceOffset >= 0 -> prevLiveSuffixSourceOffset
                hasInlineLiveSuffix && prevStaticLength > 0 ->
                    (liveSuffixSourceOffset - promotedLength).coerceAtLeast(0)
                else -> -1
            }
            if (promotedOffset >= 0) {
                val canExtendExisting = isActive(prevStaticLength) &&
                    suffixOffset + (prevStaticLength - start) == promotedOffset &&
                    clock.hasPendingReveal(
                        nowNanos = nowNanos,
                        fadeNanos = fadeNanos,
                        startOffset = suffixOffset,
                        endOffsetExclusive = promotedOffset,
                    )
                if (!canExtendExisting) {
                    start = prevStaticLength
                    suffixOffset = promotedOffset
                }
            }
            prevStaticLength = staticLength
        } else if (staticLength < prevStaticLength) {
            prevStaticLength = staticLength
            clear(staticLength)
        }

        prevLiveSuffixSourceOffset = if (hasInlineLiveSuffix) {
            liveSuffixSourceOffset
        } else {
            -1
        }

        if (!hasInlineLiveSuffix && isActive(staticLength) &&
            !hasPendingReveal(staticLength, clock, nowNanos, fadeNanos)
        ) {
            clear(staticLength)
        }
    }

    fun clear(staticLength: Int) {
        start = staticLength
        suffixOffset = -1
    }
}
