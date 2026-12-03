package app.amber.feature.voice

import android.media.AudioManager
import android.media.ToneGenerator
import kotlinx.coroutines.CancellationException
import java.util.Locale

/**
 * Governs automatic reconnect backoff and recoverability classification for unexpected
 * Codex Realtime WebRTC / Sideband drops, aligned with iOS (`[1s, 2.5s, 5s]`).
 */
object VoiceCallReconnectPolicy {
    val DEFAULT_BACKOFF_MS: List<Long> = listOf(1_000L, 2_500L, 5_000L)

    private val unrecoverableTokens = listOf(
        "unauthorized", "authentication", "forbidden", "invalid_api_key",
        "insufficient_quota", "quota", "billing", "rate_limit", "rate limit",
        "microphone permission", "recording permission",
        "尚未登录", "登录已失效", "重新登录", "额度不足", "麦克风权限", "缺少账号标识", "无权限",
    )
    private val deniedHttpStatus = Regex("\\b(?:401|402|403|429)\\b")
    private val deniedHttpCodes = setOf(401, 402, 403, 429)

    fun reconnectingStatusLine(attempt: Int, totalAttempts: Int): String {
        val safeTotal = totalAttempts.coerceAtLeast(1)
        val safeAttempt = attempt.coerceIn(1, safeTotal)
        return "网络波动，正在重连（$safeAttempt/$safeTotal）…"
    }

    fun isRecoverable(error: Throwable): Boolean {
        if (error is CancellationException) return false
        return when (error) {
            is CodexRealtimeException.Disconnected -> error.recoverable
            is CodexRealtimeException.NotSignedIn,
            is CodexRealtimeException.MissingAccountId,
            is CodexRealtimeException.InvalidUrl -> false
            is CodexRealtimeException.HttpFailure -> {
                if (error.statusCode in deniedHttpCodes) false
                else isRecoverable(error.detail)
            }
            is CodexRealtimeException.SidebandConnectFailed -> {
                if (error.statusCode in deniedHttpCodes) false
                else isRecoverable(error.detail)
            }
            is CodexRealtimeException.ServerError -> {
                isRecoverable("${error.code.orEmpty()} ${error.message.orEmpty()}")
            }
            is CodexRealtimeException.WebRtcFailure -> isRecoverable(error.message.orEmpty())
            is CodexRealtimeException.InvalidLocationHeader,
            is CodexRealtimeException.InvalidAnswerSdp,
            is CodexRealtimeException.SidebandNotConnected -> true
            else -> isRecoverable(error.message.orEmpty())
        }
    }

    fun isRecoverable(reason: String): Boolean {
        val lowered = reason.trim().lowercase(Locale.ROOT)
        if (lowered.isEmpty()) return true
        return !deniedHttpStatus.containsMatchIn(lowered) && unrecoverableTokens.none { lowered.contains(it) }
    }
}

interface VoiceCallCuePlayer {
    fun playReconnectCue()
}

/**
 * Plays a gentle, low-volume short beep cue on disconnect/reconnect so the user hears
 * an unobtrusive signal without needing to check the screen.
 */
class AndroidVoiceCallCuePlayer : VoiceCallCuePlayer {
    override fun playReconnectCue() {
        runCatching {
            val generator = ToneGenerator(AudioManager.STREAM_VOICE_CALL, RECONNECT_CUE_VOLUME)
            try {
                generator.startTone(ToneGenerator.TONE_PROP_BEEP, RECONNECT_CUE_DURATION_MS)
            } finally {
                // ToneGenerator plays asynchronously; release shortly after tone finishes on a lightweight daemon thread.
                Thread {
                    runCatching {
                        Thread.sleep((RECONNECT_CUE_DURATION_MS + 100).toLong())
                        generator.release()
                    }
                }.apply {
                    isDaemon = true
                    name = "amber-voice-cue-release"
                    start()
                }
            }
        }
    }

    companion object {
        private const val RECONNECT_CUE_VOLUME = 26
        private const val RECONNECT_CUE_DURATION_MS = 120
    }
}
