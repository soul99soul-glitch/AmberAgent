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
    private var hangupAfterPlayback: Job? = null
    private var cascadedTurn = 0L
    private var cascadedTurnOpen = false
    private var cascadedHasText = false
    private var realtimeAudible = false
    private var realtimeOutputFinished = false

    fun reset() {
        generation++
        hangupTimeout?.cancel()
        hangupTimeout = null
        hangupAfterPlayback?.cancel()
        hangupAfterPlayback = null
        cascadedTurn++
        cascadedTurnOpen = false
        cascadedHasText = false
        realtimeAudible = false
        realtimeOutputFinished = false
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
        val expectedGeneration = generation
        hangupTimeout = scope.launch {
            delay(if (realtime) 4_800L else 9_000L)
            endIfCurrent(expectedGeneration)
        }
        if (realtime) {
            if (realtimeOutputFinished && !realtimeAudible) endAfterPlayback(1_000L)
        } else if (!cascadedTurnOpen) {
            endAfterPlayback(800L)
        }
    }

    fun beginCascadedTurn(): Long {
        cascadedTurnOpen = true
        cascadedHasText = false
        return ++cascadedTurn
    }

    fun onCascadedText() {
        cascadedHasText = true
    }

    fun onCascadedTurnCompleted() {
        if (!cascadedHasText && hangupTimeout != null) endAfterPlayback(800L)
    }

    fun onCascadedPlaybackDrained(turn: Long) {
        if (turn != cascadedTurn) return
        cascadedTurnOpen = false
        if (hangupTimeout != null) endAfterPlayback(if (cascadedHasText) 0L else 800L)
    }

    fun onRealtimeOutputStarted() {
        realtimeOutputFinished = false
        hangupAfterPlayback?.cancel()
        hangupAfterPlayback = null
    }

    fun onRealtimeOutputFinished() {
        realtimeOutputFinished = true
        if (hangupTimeout != null && !realtimeAudible) endAfterPlayback(1_000L)
    }

    fun onRealtimeAudioLevel(level: Float) {
        if (!realtimeAudible && level > 0.04f) {
            realtimeAudible = true
            onRealtimeOutputStarted()
        } else if (realtimeAudible && level <= 0.04f) {
            realtimeAudible = false
            onRealtimeOutputFinished()
        }
    }

    private fun endAfterPlayback(delayMs: Long) {
        if (hangupAfterPlayback != null) return
        val expectedGeneration = generation
        if (delayMs == 0L) {
            endIfCurrent(expectedGeneration)
            return
        }
        hangupAfterPlayback = scope.launch {
            delay(delayMs)
            endIfCurrent(expectedGeneration)
        }
    }

    private fun endIfCurrent(expectedGeneration: Long) {
        if (generation == expectedGeneration && state().phase.isActive) end()
    }
}

internal fun voiceCallResult(result: String, ok: Boolean = true): JsonObject = buildJsonObject {
    put("ok", ok)
    put("result", result)
}
