package app.amber.feature.voice

import app.amber.feature.tools.GET_VOICE_COMPANION
import app.amber.feature.tools.SET_VOICE_COMPANION
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal data class CompanionTiming(val interval: Int? = null, val next: Int? = null) {
    val specified get() = interval != null || next != null

    companion object {
        fun parse(args: JsonObject): CompanionTiming? {
            fun seconds(key: String, alias: String): Int? {
                val value = args[key] ?: args[alias] ?: return null
                if (alias in args && args[alias] != value) return -1
                return (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull() ?: -1
            }
            val interval = seconds("intervalSeconds", "interval_seconds")
            val next = seconds("nextInSeconds", "next_in_seconds")
            if (interval != null && interval != 0 && interval !in 5..3600) return null
            if (next != null && next < 5) return null
            return CompanionTiming(interval, next)
        }
    }
}

/** One monotonic clock per logical call, including transport reconnects. */
internal class VoiceCompanion {
    enum class Pulse { CHECK_IN, CHAT, EXTEND, GOODBYE }

    var pacingVersion = 0L
        private set
    var intervalSeconds = 10
        private set
    private var nextDue: Long? = null
    private var until = 0L
    private var quietSince: Long? = null
    private var checkedIn = false
    private var saidGoodbye = false
    private var offered = false
    var topic: String? = null
        private set
    val active get() = until != 0L

    fun remaining(now: Long) = ((until - now).coerceAtLeast(0) + 999L).div(1000L)
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    fun connected(now: Long) {
        if (quietSince == null) quietSince = now
    }

    fun interact(now: Long) {
        pacingVersion++
        quietSince = now
        checkedIn = false
        saidGoodbye = false
    }

    // The check-in and its audio tail must not keep an abandoned call alive.
    fun assistantFinished(now: Long) {
        if (!checkedIn && !saidGoodbye) quietSince = now
    }

    private fun clearCompanion() {
        until = 0L
        nextDue = null
        intervalSeconds = 10
        topic = null
        offered = false
    }

    private fun retune(timing: CompanionTiming, now: Long) {
        timing.interval?.let { intervalSeconds = it }
        nextDue = timing.next?.let { now + it * 1000L }
    }

    fun acceptReply(reply: CompanionReply, version: Long, now: Long): String? {
        if (pacingVersion != version || (active && now >= until)) return null
        if (active && reply.timing.specified) {
            retune(reply.timing, now)
            interact(now)
        }
        return reply.say
    }

    fun execute(
        name: String, args: JsonObject?, now: Long,
        supportsTimedPrompt: Boolean = true, wallNow: Long = System.currentTimeMillis(),
    ): JsonObject {
        if (name == SET_VOICE_COMPANION) {
            if (args == null) return voiceCallResult("invalid_enabled", false)
            val enabled = (args["enabled"] as? JsonPrimitive)?.booleanOrNull
                ?: return voiceCallResult("invalid_enabled", false)
            val duration = args["durationMinutes"] ?: args["duration_minutes"]
            val minutes = if (duration == null) 30 else (duration as? JsonPrimitive)?.intOrNull
                ?.takeIf { it > 0 } ?: return voiceCallResult("invalid_duration", false)
            val timing = CompanionTiming.parse(args) ?: return voiceCallResult(
                "intervalSeconds must be 0 or an integer from 5 to 3600; nextInSeconds must be an integer >= 5", false,
            )
            if (!enabled) {
                clearCompanion()
            } else {
                if (!active || duration != null || !timing.specified) {
                    until = maxOf(until, now) + minutes * 60_000L
                    offered = false
                }
                val hint = (args["contextHint"] ?: args["context_hint"]) as? JsonPrimitive
                if (hint?.isString == true) topic = hint.content.trim().ifEmpty { null }
                if (timing.specified) retune(timing, now)
            }
            interact(now)
        } else if (name != GET_VOICE_COMPANION) return voiceCallResult("invalid_action", false)
        val remainingMinutes = (remaining(now).toLong() + 59L) / 60L
        val due = nextDue
        return buildJsonObject {
            put("enabled", active)
            put("remainingMinutes", remainingMinutes)
            put("intervalSeconds", intervalSeconds)
            put("quietMode", intervalSeconds == 0)
            put("nextInSeconds", due?.let { ((it - now).coerceAtLeast(0) + 999) / 1000 })
            put("nextDueAtMs", due?.let { wallNow + (it - now) })
            put("supportsTimedPrompt", supportsTimedPrompt)
            if (!supportsTimedPrompt) put("timedPromptNote", DUPLEX_PACING_NOTE)
            if (due != null && due > until) put("exceedsCompanionEnd", true)
            put("ok", true)
            put("in_call", true)
            put("companion_active", active)
            put("remaining_minutes", remainingMinutes)
            put("context_hint", topic)
            put("style", if (active) COMPANION_STYLE else "回到普通通话，等待用户开口。")
        }
    }

    fun pulse(now: Long, busy: Boolean, supportsTimedPrompt: Boolean = true): Pulse? {
        val since = quietSince ?: return null
        if (saidGoodbye) return null
        if (busy) {
            if (active) quietSince = now
            return null
        }
        val silence = now - since
        val expired = if (active) now >= until else silence >= 540_000L
        if (expired) {
            clearCompanion()
            pacingVersion++
            saidGoodbye = true
            return Pulse.GOODBYE
        }
        if (!supportsTimedPrompt) return null
        if (!active) {
            if (checkedIn || silence < 150_000L) return null
            checkedIn = true
            return Pulse.CHECK_IN
        }
        if (nextDue?.let { now >= it } == true) {
            nextDue = null
            quietSince = now
            return Pulse.CHAT
        }
        if (intervalSeconds == 0) return null
        val chatDue = nextDue == null && silence >= intervalSeconds * 1000L
        val offerDue = if (intervalSeconds <= 120) silence >= 10_000L else chatDue
        if (!offered && until - now <= 120_000L && offerDue) {
            offered = true
            quietSince = now
            return Pulse.EXTEND
        }
        if (!chatDue) return null
        quietSince = now
        return Pulse.CHAT
    }
}

internal const val DUPLEX_PACING_NOTE = "Gemini Duplex 1 不支持客户端定时发起语音，仍会正常听答和到期结束。"
internal const val COMPANION_STYLE = "陪聊时顺着人设和当下的话题主动接话，可以自然讲完整段故事，给对方留出接话的空间，不限定句数。"
