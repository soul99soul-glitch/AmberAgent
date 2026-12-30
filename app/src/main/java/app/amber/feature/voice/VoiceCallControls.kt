package app.amber.feature.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

/** Serializes tool actions and playback completion on the session manager's main dispatcher. */
internal class VoiceCallControls(
    private val scope: CoroutineScope,
    private val state: () -> VoiceCallUiState,
    private val selectedMode: () -> VoiceCallEngineMode,
    private val isForeground: () -> Boolean,
    private val hasMicrophonePermission: () -> Boolean,
    private val postInvite: (Uuid) -> Boolean,
    private val start: (Uuid) -> Unit,
    private val end: () -> Unit,
) {
    @Volatile
    var generation = 0L
        private set
    val ending get() = hangupTimeout != null
    private var hangupTimeout: Job? = null
    private var bufferedEnd = false
    private var audioProgress = false
    private var cascadedTurn = 0L
    private var cascadedTurnOpen = false
    private var cascadedHasText = false
    private var realtimeAudible = false
    private var automatic = false
    private var farewellStarted = false
    private var farewellFinished = false
    private var lastPlayedFrame = 0L

    fun reset() {
        generation++
        hangupTimeout?.cancel()
        hangupTimeout = null
        bufferedEnd = false
        audioProgress = false
        cascadedTurn++
        cascadedTurnOpen = false
        cascadedHasText = false
        realtimeAudible = false
        automatic = false
    }

    /** Begin before sending the farewell so a stalled send or missing drain cannot strand the call. */
    fun beginAutomaticGoodbye() {
        if (ending) return
        automatic = true
        farewellStarted = false
        farewellFinished = false
        lastPlayedFrame = 0L
        armTimeout(FAREWELL_STALL_MS)
    }

    fun cancelAutomaticGoodbye() {
        if (!automatic) return
        hangupTimeout?.cancel()
        hangupTimeout = null
        bufferedEnd = false
        automatic = false
    }

    fun onFarewellDrained() {
        if (automatic) endAfterPlayback(if (state().isRealtimeFullDuplex) 1_000L else 800L)
    }

    fun execute(conversationId: Uuid, runGeneration: Long, action: String, immediate: Boolean): JsonObject {
        val call = state()
        val foreground = isForeground()
        val microphone = hasMicrophonePermission()
        return when (action) {
            "status" -> buildJsonObject {
                val ownCall = call.takeIf { it.conversationId == conversationId }
                val phase = ownCall?.phase ?: VoiceCallPhase.IDLE
                put("ok", true)
                put("in_call", phase.isActive)
                put("mode", when (ownCall?.takeIf { it.phase.isActive }?.callEngineMode ?: selectedMode()) {
                    VoiceCallEngineMode.CASCADED -> "standard"
                    VoiceCallEngineMode.CODEX_REALTIME,
                    VoiceCallEngineMode.GEMINI_LIVE,
                    VoiceCallEngineMode.DASHSCOPE_REALTIME,
                    -> "realtime"
                })
                put("state", phase.name.lowercase())
                put("conversation_id", ownCall?.conversationId?.toString())
                put("app_in_foreground", foreground)
                put("microphone_permission", microphone)
            }
            "start" -> when {
                call.phase.isActive && call.conversationId == conversationId -> voiceCallResult("already_active")
                call.phase.isActive -> voiceCallResult("busy_in_other_conversation", ok = false)
                !foreground -> if (postInvite(conversationId)) {
                    voiceCallResult("notification_sent")
                } else {
                    voiceCallResult("notification_unavailable", ok = false)
                }
                !microphone -> voiceCallResult("permission_required", ok = false)
                else -> {
                    start(conversationId)
                    if (state().phase.isActive) voiceCallResult("started")
                    else voiceCallResult("start_failed", ok = false)
                }
            }
            "end" -> when {
                !call.phase.isActive -> voiceCallResult("not_in_call")
                call.conversationId != conversationId -> voiceCallResult("busy_in_other_conversation", ok = false)
                runGeneration != generation -> voiceCallResult("stale_call", ok = false)
                immediate -> {
                    end()
                    voiceCallResult("ended")
                }
                else -> {
                    requestGracefulEnd(call.isRealtimeFullDuplex)
                    voiceCallResult("ending_after_playback")
                }
            }
            else -> voiceCallResult("invalid_action", ok = false)
        }
    }

    private fun requestGracefulEnd(realtime: Boolean) {
        if (hangupTimeout != null) return
        when {
            realtime -> armTimeout(4_800L)
            !cascadedTurnOpen -> endAfterPlayback(800L)
            cascadedHasText -> armTimeout(90_000L)
            else -> armTimeout(60_000L)
        }
    }

    private fun armTimeout(timeoutMs: Long) {
        val expectedGeneration = generation
        hangupTimeout?.cancel()
        hangupTimeout = scope.launch {
            do {
                audioProgress = false
                delay(timeoutMs)
            } while (audioProgress)
            endIfCurrent(expectedGeneration)
        }
    }

    fun onSentenceStarted() {
        if (automatic) return armTimeout(FAREWELL_STALL_MS)
        if (ending && cascadedHasText && !bufferedEnd) armTimeout(90_000L)
    }

    fun beginCascadedTurn(): Long {
        cascadedTurnOpen = true
        cascadedHasText = false
        return ++cascadedTurn
    }

    fun onCascadedText() {
        cascadedHasText = true
        onSentenceStarted()
    }

    fun onCascadedTurnCompleted() {
        if (!automatic && !cascadedHasText && hangupTimeout != null) endAfterPlayback(800L)
    }

    fun onCascadedPlaybackDrained(turn: Long) {
        if (turn != cascadedTurn) return
        cascadedTurnOpen = false
        if (!automatic && hangupTimeout != null) endAfterPlayback(800L)
    }

    fun onRealtimeUserTranscriptStarted(delta: String) {
        if (!automatic || delta.isNotBlank()) onRealtimeOutputStarted()
    }

    fun onRealtimeOutputStarted() {
        if (automatic) {
            farewellStarted = true
            farewellFinished = false
            bufferedEnd = false
            return armTimeout(FAREWELL_STALL_MS)
        }
        if (ending && bufferedEnd) armTimeout(4_800L)
        bufferedEnd = false
        audioProgress = ending
    }

    fun onRealtimeOutputFinished(queued: Boolean = false) {
        if (automatic) {
            // Providers can send duplicate IDLE/response.done before the farewell starts.
            if (!farewellStarted && !queued) return
            farewellFinished = true
            if (!queued && !realtimeAudible) onFarewellDrained()
            return
        }
        if (hangupTimeout != null && !queued && !realtimeAudible) endAfterPlayback(1_000L)
    }

    fun onRealtimeAudioLevel(level: Float, frames: VoicePlaybackFrames? = null) {
        if (automatic) {
            // A quiet syllable is not a turn boundary. Gemini can still have queued PCM after turnComplete.
            val playing = level >= 0.015f || (frames != null && frames.played < frames.received)
            if (playing) {
                farewellStarted = true
                if (!realtimeAudible || bufferedEnd) {
                    bufferedEnd = false
                    armTimeout(FAREWELL_STALL_MS)
                }
                if (level >= 0.015f || (frames != null && frames.played > lastPlayedFrame)) audioProgress = true
            } else if (farewellFinished) {
                onFarewellDrained()
            }
            realtimeAudible = playing
            lastPlayedFrame = frames?.played ?: 0L
            return
        }
        val playing = level > 0.04f || (frames != null && frames.played < frames.received)
        if (ending && playing && (level > 0.04f || (frames != null && frames.played > lastPlayedFrame))) audioProgress = true
        lastPlayedFrame = frames?.played ?: 0L
        if (!realtimeAudible && playing) {
            realtimeAudible = true
            onRealtimeOutputStarted()
        } else if (realtimeAudible && !playing) {
            realtimeAudible = false
            onRealtimeOutputFinished()
        }
    }

    private fun endAfterPlayback(delayMs: Long) {
        if (bufferedEnd) return
        bufferedEnd = true
        armTimeout(delayMs)
    }

    private fun endIfCurrent(expectedGeneration: Long) {
        if (generation == expectedGeneration && state().phase.isActive) end()
    }
}

private const val FAREWELL_STALL_MS = 45_000L

internal fun voiceCallResult(result: String, ok: Boolean = true): JsonObject = buildJsonObject {
    put("ok", ok)
    put("result", result)
}
