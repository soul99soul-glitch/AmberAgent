package app.amber.feature.prompts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import app.amber.feature.runtime.ToolActivityStatus
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Four user-configurable persona avatar slots aligned across all Amber clients:
 * - [IDLE]: ambient idle motion (Muse cadence: rest on frame 0, play 1 full pass every 6–12s)
 * - [WORKING]: thinking, streaming, coding, general tools, phone automation
 * - [HANDOFF]: cross-device handoff, delegation, file relay, remote device/screen tools
 * - [SEARCHING]: web search, memory/file/mail/calendar/code search & lookup tools
 */
enum class PersonaAvatarSlot(val key: String) {
    IDLE("idle"),
    WORKING("working"),
    HANDOFF("handoff"),
    SEARCHING("searching"),
    ;

    companion object {
        fun fromKey(raw: String?): PersonaAvatarSlot? =
            entries.firstOrNull { it.key.equals(raw?.trim(), ignoreCase = true) }
    }
}

/**
 * Live runtime visual state of the persona medallion, including compatibility states
 * [NEEDS_INPUT] and [BLOCKED] (which preserve existing status accents and gracefully fall back
 * to [PersonaAvatarSlot.IDLE] -> [PersonaAvatarSlot.WORKING] visuals).
 */
enum class PersonaAvatarRuntimeState {
    IDLE,
    WORKING,
    HANDOFF,
    SEARCHING,
    NEEDS_INPUT,
    BLOCKED,
    ;

    val isLoopingState: Boolean
        get() = this == WORKING || this == HANDOFF || this == SEARCHING

    /** Ordered slot fallback chain for resolving a configured custom avatar asset. */
    fun fallbackSlotOrder(): List<PersonaAvatarSlot> = when (this) {
        IDLE -> listOf(PersonaAvatarSlot.IDLE)
        WORKING -> listOf(PersonaAvatarSlot.WORKING, PersonaAvatarSlot.IDLE)
        HANDOFF -> listOf(PersonaAvatarSlot.HANDOFF, PersonaAvatarSlot.WORKING, PersonaAvatarSlot.IDLE)
        SEARCHING -> listOf(PersonaAvatarSlot.SEARCHING, PersonaAvatarSlot.WORKING, PersonaAvatarSlot.IDLE)
        NEEDS_INPUT -> listOf(PersonaAvatarSlot.IDLE, PersonaAvatarSlot.WORKING)
        BLOCKED -> listOf(PersonaAvatarSlot.IDLE, PersonaAvatarSlot.WORKING)
    }
}

@Immutable
data class PersonaAvatarAsset(
    val slot: PersonaAvatarSlot,
    val filePath: String,
    val mimeType: String,
    val isAnimated: Boolean,
    val updatedAtEpochMs: Long,
    val byteSize: Long,
)

@Immutable
data class PersonaAvatarStatePack(
    val assets: Map<PersonaAvatarSlot, PersonaAvatarAsset> = emptyMap(),
    val legacyStaticBytes: ByteArray? = null,
) {
    val hasAnyCustomAvatar: Boolean
        get() = assets.isNotEmpty() || (legacyStaticBytes != null && legacyStaticBytes.isNotEmpty())

    fun assetForSlot(slot: PersonaAvatarSlot): PersonaAvatarAsset? = assets[slot]

    /**
     * Resolves the best matching custom asset for [runtimeState] using its fallback chain.
     * Returns `null` when no matching state slot is configured (so caller may fall back to
     * [legacyStaticBytes] or the built-in default Amber Fox).
     */
    fun resolveAsset(runtimeState: PersonaAvatarRuntimeState): PersonaAvatarAsset? {
        for (slot in runtimeState.fallbackSlotOrder()) {
            assets[slot]?.let { return it }
        }
        return null
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PersonaAvatarStatePack) return false
        if (assets != other.assets) return false
        return legacyStaticBytes.contentEquals(other.legacyStaticBytes)
    }

    override fun hashCode(): Int {
        var result = assets.hashCode()
        result = 31 * result + (legacyStaticBytes?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * Classifies an active tool name into its semantic avatar slot (`HANDOFF`, `SEARCHING`, or `WORKING`).
 */
internal fun classifyPersonaAvatarToolSlot(toolName: String?): PersonaAvatarSlot {
    val normalized = toolName?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (normalized.isEmpty()) return PersonaAvatarSlot.WORKING

    if (normalized in INTERNAL_WORKING_TOOLS) return PersonaAvatarSlot.WORKING
    if (isHandoffToolName(normalized)) return PersonaAvatarSlot.HANDOFF
    if (isSearchingToolName(normalized)) return PersonaAvatarSlot.SEARCHING
    return PersonaAvatarSlot.WORKING
}

/**
 * Pure internal framework meta-tools (tool catalog discovery & search diagnostics)
 * that should stay on [PersonaAvatarSlot.WORKING] even when their names contain
 * `search_` or `_search`.
 */
private val INTERNAL_WORKING_TOOLS = setOf(
    "tool_search",
    "tools_list",
    "tool_policy_explain",
    "search_sources_status",
    "search_strategy_explain",
)

private val EXACT_HANDOFF_TOOLS = setOf(
    "handoff_to_device",
    "delegate_to",
    "send_to_device",
    "relay_send_to_device",
    "relay_receive_item",
    "relay_list_inbox",
    "device_send_file",
    "device_call",
    "device_list",
    "device_wake",
    "device_screen_snapshot",
    "device_screen_record",
    "mac_run_task",
)

private val HANDOFF_TOOL_PREFIXES = listOf(
    "handoff_",
    "delegate_",
    "relay_",
    "device_screen_",
    "device_send_",
    "cross_device_",
)

private fun isHandoffToolName(name: String): Boolean {
    if (name in EXACT_HANDOFF_TOOLS) return true
    return HANDOFF_TOOL_PREFIXES.any { name.startsWith(it) }
}

private val EXACT_SEARCHING_TOOLS = setOf(
    "web_search",
    "search_web",
    "scrape_web",
    "webview_open",
    "webview_wait_for_load",
    "webview_read",
    "search",
    "memory_search",
    "memory_query",
    "memory_list",
    "memory_read",
    "memory_tool",
    "read_file",
    "file_read",
    "file_search",
    "file_list",
    "pdf_read",
    "office_read",
    "icloud_list",
    "icloud_read",
    "grep",
    "ripgrep",
    "glob",
    "find_files",
    "media_search",
    "calendar_list",
    "calendar_search",
    "calendar_query",
    "mail_search",
    "mail_list",
    "email_search",
    "email_list",
    "notes_search",
    "notes_list",
    "contacts_search",
)

private val SEARCHING_TOOL_SUBSTRINGS = listOf(
    "_search",
    "_query",
    "_lookup",
    "_find",
    "_grep",
)

private val SEARCHING_TOOL_PREFIXES = listOf(
    "search_",
    "find_",
    "lookup_",
    "grep_",
    "calendar_read",
    "mail_read",
    "email_read",
    "notes_read",
)

private fun isSearchingToolName(name: String): Boolean {
    if (name in EXACT_SEARCHING_TOOLS) return true
    if (SEARCHING_TOOL_PREFIXES.any { name.startsWith(it) }) return true
    return SEARCHING_TOOL_SUBSTRINGS.any { name.contains(it) }
}

/**
 * Selects the highest-priority active tool name among concurrent unfinished tools:
 * `HANDOFF > SEARCHING > WORKING`.
 */
internal fun selectHighestPriorityAvatarTool(toolNames: Collection<String>): String? {
    var bestName: String? = null
    var bestRank = Int.MAX_VALUE
    for (raw in toolNames) {
        val normalized = raw.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty() || normalized == "agent_idle") continue
        val rank = when (classifyPersonaAvatarToolSlot(normalized)) {
            PersonaAvatarSlot.HANDOFF -> 0
            PersonaAvatarSlot.SEARCHING -> 1
            PersonaAvatarSlot.WORKING, PersonaAvatarSlot.IDLE -> 2
        }
        if (rank < bestRank) {
            bestRank = rank
            bestName = raw
            if (rank == 0) break
        }
    }
    return bestName
}

/**
 * Resolves the live [PersonaAvatarRuntimeState] from current conversation & tool execution signals.
 */
internal fun resolvePersonaAvatarRuntimeState(
    generating: Boolean,
    activeToolName: String? = null,
    activeToolStatus: ToolActivityStatus? = null,
    isHandoffActive: Boolean = false,
    needsInput: Boolean = false,
    blocked: Boolean = false,
    activeToolNames: Collection<String> = emptyList(),
): PersonaAvatarRuntimeState {
    if (blocked) return PersonaAvatarRuntimeState.BLOCKED
    val normalizedTool = activeToolName?.trim()?.lowercase(Locale.ROOT).orEmpty()
    val hasAskUser = normalizedTool == "ask_user" ||
        activeToolNames.any { it.trim().equals("ask_user", ignoreCase = true) }
    if (needsInput ||
        activeToolStatus == ToolActivityStatus.WAITING_FOR_PERMISSION ||
        hasAskUser
    ) {
        return PersonaAvatarRuntimeState.NEEDS_INPUT
    }
    if (isHandoffActive) return PersonaAvatarRuntimeState.HANDOFF

    val statusAllowsRunning = activeToolStatus == null || activeToolStatus == ToolActivityStatus.RUNNING
    val prioritizedTool = if (statusAllowsRunning) {
        val candidates = if (activeToolNames.isEmpty()) {
            listOfNotNull(activeToolName)
        } else {
            buildList(activeToolNames.size + 1) {
                activeToolName?.let(::add)
                addAll(activeToolNames)
            }
        }
        selectHighestPriorityAvatarTool(candidates)
    } else {
        null
    }
    if (prioritizedTool != null) {
        return when (classifyPersonaAvatarToolSlot(prioritizedTool)) {
            PersonaAvatarSlot.HANDOFF -> PersonaAvatarRuntimeState.HANDOFF
            PersonaAvatarSlot.SEARCHING -> PersonaAvatarRuntimeState.SEARCHING
            PersonaAvatarSlot.WORKING, PersonaAvatarSlot.IDLE -> PersonaAvatarRuntimeState.WORKING
        }
    }

    if (generating) return PersonaAvatarRuntimeState.WORKING
    return PersonaAvatarRuntimeState.IDLE
}

/**
 * Pure state stabilizer for 4-state animated persona avatars (aligned with iOS/macOS):
 * - `IDLE -> active`: immediate (`0ms`).
 * - `WORKING -> HANDOFF/SEARCHING`: debounced (`400ms`) when entered directly from `IDLE`,
 *   or `max(400ms, minActiveDwellMs)` (`2.0s`) after returning to `WORKING` from `HANDOFF`/`SEARCHING`.
 * - `HANDOFF <-> SEARCHING`: respects minimum active GIF dwell (`2.0s`) + enter debounce (`400ms`).
 * - `HANDOFF/SEARCHING -> WORKING`: sticky hold (`2.0s`) across brief inter-tool gaps.
 * - `active -> IDLE`: crisp settle (`300ms`) once the turn truly finishes.
 * - `NEEDS_INPUT` / `BLOCKED`: immediate (`0ms`).
 */
internal data class PersonaAvatarStateStabilizer(
    val displayedState: PersonaAvatarRuntimeState = PersonaAvatarRuntimeState.IDLE,
    val enteredDisplayedAtMs: Long? = null,
    val enteredWorkingDirectlyFromIdle: Boolean = false,
    val pendingTarget: PersonaAvatarRuntimeState? = null,
    val pendingReadyAtMs: Long? = null,
    val toolEnterDebounceMs: Long = DEFAULT_TOOL_ENTER_DEBOUNCE_MS,
    val minActiveDwellMs: Long = DEFAULT_MIN_ACTIVE_DWELL_MS,
    val toolStickyHoldMs: Long = DEFAULT_TOOL_STICKY_HOLD_MS,
    val returnToIdleDebounceMs: Long = DEFAULT_RETURN_TO_IDLE_DEBOUNCE_MS,
) {
    fun reduceInput(
        rawTarget: PersonaAvatarRuntimeState,
        nowMs: Long,
    ): PersonaAvatarStateStabilizer {
        if (enteredDisplayedAtMs == null && displayedState == rawTarget) {
            return copy(
                enteredDisplayedAtMs = nowMs,
                pendingTarget = null,
                pendingReadyAtMs = null,
            )
        }
        if (rawTarget == displayedState) {
            return if (pendingTarget == null && pendingReadyAtMs == null) {
                this
            } else {
                copy(pendingTarget = null, pendingReadyAtMs = null)
            }
        }

        // Urgent states and IDLE -> active take effect immediately (0ms).
        if (rawTarget == PersonaAvatarRuntimeState.NEEDS_INPUT ||
            rawTarget == PersonaAvatarRuntimeState.BLOCKED ||
            (!displayedState.isLoopingState && rawTarget.isLoopingState)
        ) {
            return transitionTo(target = rawTarget, nowMs = nowMs)
        }

        val readyAt = if (pendingTarget == rawTarget && pendingReadyAtMs != null) {
            pendingReadyAtMs
        } else {
            computeTargetReadyAtMs(rawTarget = rawTarget, nowMs = nowMs)
        }
        return if (nowMs >= readyAt) {
            transitionTo(target = rawTarget, nowMs = nowMs)
        } else if (pendingTarget == rawTarget && pendingReadyAtMs == readyAt) {
            this
        } else {
            copy(pendingTarget = rawTarget, pendingReadyAtMs = readyAt)
        }
    }

    fun nextUpdateDelayMs(nowMs: Long): Long? {
        val target = pendingTarget ?: return null
        val readyAt = pendingReadyAtMs ?: return null
        if (target == displayedState) return null
        return (readyAt - nowMs).coerceAtLeast(0L)
    }

    fun reduceTimerElapsed(nowMs: Long): PersonaAvatarStateStabilizer {
        val target = pendingTarget ?: return this
        val readyAt = pendingReadyAtMs ?: return copy(pendingTarget = null, pendingReadyAtMs = null)
        if (target == displayedState) {
            return copy(pendingTarget = null, pendingReadyAtMs = null)
        }
        if (nowMs < readyAt) return this
        return transitionTo(target = target, nowMs = nowMs)
    }

    private fun transitionTo(
        target: PersonaAvatarRuntimeState,
        nowMs: Long,
    ): PersonaAvatarStateStabilizer = copy(
        displayedState = target,
        enteredDisplayedAtMs = nowMs,
        enteredWorkingDirectlyFromIdle =
            displayedState == PersonaAvatarRuntimeState.IDLE &&
                target == PersonaAvatarRuntimeState.WORKING,
        pendingTarget = null,
        pendingReadyAtMs = null,
    )

    private fun computeTargetReadyAtMs(
        rawTarget: PersonaAvatarRuntimeState,
        nowMs: Long,
    ): Long {
        val enteredAt = enteredDisplayedAtMs ?: nowMs
        val minDwellReadyAt = enteredAt + minActiveDwellMs.coerceAtLeast(0L)
        val enterDebounceReadyAt = nowMs + toolEnterDebounceMs.coerceAtLeast(0L)
        return when {
            rawTarget == PersonaAvatarRuntimeState.IDLE ->
                nowMs + returnToIdleDebounceMs.coerceAtLeast(0L)

            displayedState == PersonaAvatarRuntimeState.WORKING &&
                (rawTarget == PersonaAvatarRuntimeState.HANDOFF || rawTarget == PersonaAvatarRuntimeState.SEARCHING) ->
                if (enteredWorkingDirectlyFromIdle) {
                    enterDebounceReadyAt
                } else {
                    maxOf(enterDebounceReadyAt, minDwellReadyAt)
                }

            (displayedState == PersonaAvatarRuntimeState.HANDOFF || displayedState == PersonaAvatarRuntimeState.SEARCHING) &&
                rawTarget == PersonaAvatarRuntimeState.WORKING ->
                maxOf(nowMs + toolStickyHoldMs.coerceAtLeast(0L), minDwellReadyAt)

            (displayedState == PersonaAvatarRuntimeState.HANDOFF || displayedState == PersonaAvatarRuntimeState.SEARCHING) &&
                (rawTarget == PersonaAvatarRuntimeState.HANDOFF || rawTarget == PersonaAvatarRuntimeState.SEARCHING) ->
                maxOf(enterDebounceReadyAt, minDwellReadyAt)

            else -> nowMs
        }
    }

    companion object {
        const val DEFAULT_TOOL_ENTER_DEBOUNCE_MS: Long = 400L
        const val DEFAULT_MIN_ACTIVE_DWELL_MS: Long = 2_000L
        const val DEFAULT_TOOL_STICKY_HOLD_MS: Long = 2_000L
        const val DEFAULT_RETURN_TO_IDLE_DEBOUNCE_MS: Long = 300L
    }
}

private class PersonaAvatarStabilizerHolder(
    var state: PersonaAvatarStateStabilizer,
) {
    fun readForRevision(@Suppress("UNUSED_PARAMETER") revision: Int): PersonaAvatarStateStabilizer = state
}

@Composable
internal fun rememberStabilizedPersonaAvatarState(
    rawState: PersonaAvatarRuntimeState,
    resetKey: Any? = Unit,
    clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
): PersonaAvatarRuntimeState {
    val holder = remember(resetKey) {
        PersonaAvatarStabilizerHolder(
            PersonaAvatarStateStabilizer(
                displayedState = rawState,
                enteredDisplayedAtMs = clockMs(),
            ),
        )
    }
    val timerRevision = remember(resetKey) { mutableIntStateOf(0) }
    val evaluated = holder.readForRevision(timerRevision.intValue).reduceInput(
        rawTarget = rawState,
        nowMs = clockMs(),
    )
    SideEffect {
        holder.state = evaluated
    }
    LaunchedEffect(resetKey, evaluated.pendingTarget, evaluated.pendingReadyAtMs) {
        if (evaluated.pendingTarget == null || evaluated.pendingReadyAtMs == null) return@LaunchedEffect
        while (true) {
            val current = holder.state
            val delayMs = current.nextUpdateDelayMs(clockMs()) ?: break
            if (delayMs > 0L) delay(delayMs)
            val now = clockMs()
            val latest = holder.state
            val next = latest.reduceTimerElapsed(now)
            if (next != latest) {
                holder.state = next
                timerRevision.intValue += 1
                break
            }
            if (next.pendingTarget == null) break
            delay(1L)
        }
    }
    return evaluated.displayedState
}

/**
 * Muse-style idle animation cadence & visibility policy:
 * - Rests calmly on frame 0 between bursts for 6–12 seconds (never loops relentlessly).
 * - Automatically suspends to frame 0 when backgrounded, occluded by a modal/drawer/sheet,
 *   or when system `ANIMATOR_DURATION_SCALE == 0`.
 */
internal object MuseIdleAnimationSchedule {
    const val MIN_IDLE_REST_MS: Long = 6_000L
    const val MAX_IDLE_REST_MS: Long = 12_000L
    const val STATE_CROSSFADE_MS: Int = 150
    const val TARGET_DECODE_MIN_PX: Int = 160
    const val TARGET_DECODE_MAX_PX: Int = 240

    fun nextIdleRestDelayMs(randomFraction: Float): Long {
        val clamped = if (randomFraction.isFinite()) randomFraction.coerceIn(0f, 1f) else 0.5f
        val span = (MAX_IDLE_REST_MS - MIN_IDLE_REST_MS).toFloat()
        return MIN_IDLE_REST_MS + (span * clamped).toLong()
    }

    fun shouldAnimate(
        isForeground: Boolean,
        isOccluded: Boolean,
        animatorDurationScale: Float,
    ): Boolean = isForeground && !isOccluded && animatorDurationScale.isFinite() && animatorDurationScale > 0f

    fun clampedDecodeTargetPx(desiredPx: Int): Int =
        desiredPx.coerceIn(TARGET_DECODE_MIN_PX, TARGET_DECODE_MAX_PX)
}

/**
 * Detects container format & animation capability from raw file magic bytes without full frame decoding.
 */
internal data class DetectedAvatarFormat(
    val mimeType: String,
    val extension: String,
    val isAnimated: Boolean,
)

internal fun detectAvatarMediaFormat(bytes: ByteArray): DetectedAvatarFormat? {
    if (bytes.size < 12) return null
    // GIF87a / GIF89a
    if (bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == '8'.code.toByte() &&
        (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
        bytes[5] == 'a'.code.toByte()
    ) {
        return DetectedAvatarFormat(mimeType = "image/gif", extension = "gif", isAnimated = true)
    }
    // RIFF....WEBP (check VP8X animation flag or ANIM chunk)
    if (bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() &&
        bytes[11] == 'P'.code.toByte()
    ) {
        val animated = isAnimatedWebP(bytes)
        return DetectedAvatarFormat(mimeType = "image/webp", extension = "webp", isAnimated = animated)
    }
    // PNG
    if (bytes[0] == 0x89.toByte() &&
        bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() &&
        bytes[3] == 0x47.toByte()
    ) {
        return DetectedAvatarFormat(mimeType = "image/png", extension = "png", isAnimated = false)
    }
    // JPEG
    if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
        return DetectedAvatarFormat(mimeType = "image/jpeg", extension = "jpg", isAnimated = false)
    }
    return null
}

private fun isAnimatedWebP(bytes: ByteArray): Boolean {
    // Extended WebP VP8X chunk starts at offset 12; feature flags byte at offset 20, bit 1 (0x02) = animation.
    if (bytes.size >= 21 &&
        bytes[12] == 'V'.code.toByte() &&
        bytes[13] == 'P'.code.toByte() &&
        bytes[14] == '8'.code.toByte() &&
        bytes[15] == 'X'.code.toByte()
    ) {
        if ((bytes[20].toInt() and 0x02) != 0) return true
    }
    // Fallback scan for "ANIM" FourCC inside first 512 bytes.
    val limit = minOf(bytes.size - 4, 512)
    for (i in 12..limit) {
        if (bytes[i] == 'A'.code.toByte() &&
            bytes[i + 1] == 'N'.code.toByte() &&
            bytes[i + 2] == 'I'.code.toByte() &&
            bytes[i + 3] == 'M'.code.toByte()
        ) {
            return true
        }
    }
    return false
}
