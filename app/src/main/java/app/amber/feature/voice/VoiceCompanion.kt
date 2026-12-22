package app.amber.feature.voice

import app.amber.feature.tools.GET_VOICE_COMPANION
import app.amber.feature.tools.SET_VOICE_COMPANION
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** One monotonic clock per logical call, including transport reconnects. */
internal class VoiceCompanion {
    enum class Pulse { CHAT, EXTEND, GOODBYE }

    private var until = 0L
    private var quietSince = 0L
    private var offered = false
    var topic: String? = null
        private set
    val active get() = until != 0L

    fun remaining(now: Long) = ((until - now).coerceAtLeast(0) + 999L).div(1000L)
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    fun interact(now: Long) { quietSince = now }

    fun execute(name: String, args: JsonObject?, now: Long): JsonObject {
        if (name == SET_VOICE_COMPANION) {
            if (args == null) return voiceCallResult("invalid_enabled", false)
            val enabled = (args["enabled"] as? JsonPrimitive)?.booleanOrNull
                ?: return voiceCallResult("invalid_enabled", false)
            val duration = args["durationMinutes"] ?: args["duration_minutes"]
            val minutes = if (duration == null) 30 else (duration as? JsonPrimitive)?.intOrNull
                ?.takeIf { it > 0 } ?: return voiceCallResult("invalid_duration", false)
            val hint = (args["contextHint"] ?: args["context_hint"]) as? JsonPrimitive
            if (!enabled || until <= now) topic = null
            if (enabled && hint?.isString == true) topic = hint.content.trim().ifEmpty { null }
            until = if (enabled) maxOf(until, now) + minutes * 60_000L else 0L
            offered = false
            interact(now)
        } else if (name != GET_VOICE_COMPANION) return voiceCallResult("invalid_action", false)
        return buildJsonObject {
            put("ok", true)
            put("in_call", true)
            put("companion_active", active)
            put("remaining_minutes", (remaining(now).toLong() + 59L) / 60L)
            put("context_hint", topic)
            put("style", if (active) COMPANION_STYLE else "回到普通通话，等待用户开口。")
        }
    }

    fun pulse(now: Long, busy: Boolean): Pulse? {
        if (!active) return null
        if (busy) {
            interact(now)
            return null
        }
        if (now >= until) {
            until = 0L
            topic = null
            return Pulse.GOODBYE
        }
        if (now - quietSince < 10_000L) return null
        interact(now)
        if (!offered && until - now <= 120_000L) {
            offered = true
            return Pulse.EXTEND
        }
        return Pulse.CHAT
    }
}

internal const val COMPANION_STYLE = "陪聊时顺着人设和当下的话题主动接话，可以自然讲完整段故事，给对方留出接话的空间，不限定句数。"
