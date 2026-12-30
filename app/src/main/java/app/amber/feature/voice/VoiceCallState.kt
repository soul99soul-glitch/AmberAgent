package app.amber.feature.voice

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Full-duplex voice call lifecycle phases.
 */
enum class VoiceCallPhase(val displayTitle: String) {
    IDLE("未通话"),
    CONNECTING("正在接通…"),
    RECONNECTING("正在重连…"),
    LISTENING("正在聆听"),
    HEARING("听见你在说…"),
    THINKING("正在思考"),
    ACTING("正在处理任务"),
    SPEAKING("正在说话"),
    INTERRUPTED("已打断，请说"),
    FAILED("通话中断"),
    ENDED("通话已结束");

    val isActive: Boolean
        get() = when (this) {
            CONNECTING, RECONNECTING, LISTENING, HEARING, THINKING, ACTING, SPEAKING, INTERRUPTED -> true
            IDLE, FAILED, ENDED -> false
        }

    val keepsCallSurfaceVisible: Boolean
        get() = isActive || this == FAILED

    internal val isConnecting: Boolean
        get() = this == CONNECTING || this == RECONNECTING

    val acceptsUserSpeech: Boolean
        get() = this == LISTENING || this == HEARING || this == INTERRUPTED
}

enum class VoiceCallPresentationMode {
    INLINE_TALK_BAR,
    IMMERSIVE_ORB,
}

enum class VoiceAudioRoute(val displayTitle: String) {
    SPEAKER("扬声器"),
    RECEIVER("听筒"),
    BLUETOOTH("蓝牙耳机"),
    HEADPHONES("耳机");

    val isHeadworn: Boolean
        get() = this == BLUETOOTH || this == HEADPHONES
}

/**
 * Semantic endpointing wait durations for continuous speech recognition.
 */
object VoiceSemanticEndpointingPolicy {
    const val REGULAR_SILENCE_MS: Long = 1_050L
    const val INCOMPLETE_CLAUSE_SILENCE_MS: Long = 1_750L

    private val incompleteTrailingMarks = listOf(
        "，", ",", "、", "：", ":", "…", "...", "—", "-", "；", ";",
    )

    private val incompleteTrailingConnectors = listOf(
        "然后呢", "然后", "但是", "不过", "因为", "所以", "如果", "就是",
        "那个", "嗯", "啊", "还有", "另外", "我想问一下", "我想问",
        "请问一下", "帮我看一下", "麻烦帮我", "顺便", "其实",
        "and", "but", "so", "because", "if", "well", "um", "uh", "like",
    )

    fun recommendedSilenceMs(partialTranscript: String): Long {
        val trimmed = partialTranscript.trim()
        if (trimmed.isEmpty()) return REGULAR_SILENCE_MS

        if (incompleteTrailingMarks.any { trimmed.endsWith(it) }) {
            return INCOMPLETE_CLAUSE_SILENCE_MS
        }

        val lowered = trimmed.lowercase(Locale.ROOT)
        for (connector in incompleteTrailingConnectors) {
            val isAscii = connector.all { it.code < 128 }
            if (isAscii) {
                if (lowered == connector || lowered.endsWith(" $connector")) {
                    return INCOMPLETE_CLAUSE_SILENCE_MS
                }
            } else if (lowered.endsWith(connector)) {
                return INCOMPLETE_CLAUSE_SILENCE_MS
            }
        }
        return REGULAR_SILENCE_MS
    }
}

internal class VoiceBargeInPatience {
    private var playbackStartMs: Long? = null
    private var consecutive = 0
    private var pending: Int? = null
    val detected get() = pending != null
    val floorMs get() = when (pending ?: consecutive) {
        0 -> 0L
        1 -> 2_400L
        else -> 3_200L
    }

    fun beginPlayback() {
        playbackStartMs = null
        pending = null
    }

    fun playbackStarted(nowMs: Long) {
        if (playbackStartMs == null) playbackStartMs = nowMs
    }

    fun detect(nowMs: Long) {
        if (detected) return
        val rapid = nowMs - (playbackStartMs ?: nowMs) <= 5_000L
        pending = if (rapid) minOf(2, consecutive + 1) else 0
    }

    fun confirm(nowMs: Long) {
        detect(nowMs)
        consecutive = checkNotNull(pending)
        pending = null
        playbackStartMs = null
    }

    fun discard() { pending = null }

    fun reset(keepPlaybackStart: Boolean = false) {
        pending = null
        consecutive = 0
        if (!keepPlaybackStart) playbackStartMs = null
    }
}

/**
 * Classifies explicit barge-in stop commands vs lightweight backchannel acknowledgements.
 */
object VoiceBargeInPolicy {
    const val SUSTAINED_SPEECH_MS: Long = 220L
    const val INTERRUPT_FADE_OUT_MS: Long = 50L
    const val INTERRUPTED_BANNER_MS: Long = 1_400L

    private val backchannelWords = setOf(
        "嗯", "嗯嗯", "哦", "噢", "啊", "好", "好的", "好嘞", "好哒", "行", "行吧",
        "对", "对对", "对的", "是的", "明白", "收到", "了解", "知道了", "继续", "可以",
        "ok", "okay", "yeah", "yep", "yes", "uh-huh", "uh huh", "mm", "mhm", "mm-hmm", "got it", "right",
    )

    private val explicitStopWords = setOf(
        "停", "停一下", "先停一下", "别说了", "先别说了", "先别发了", "别发了",
        "停止", "暂停", "取消", "算了", "不用了", "打住",
        "stop", "stop it", "cancel", "hold on", "wait stop", "never mind",
    )

    fun shouldTriggerAutomaticBargeIn(
        mode: VoiceCallInterruptMode,
        route: VoiceAudioRoute,
    ): Boolean = when (mode) {
        VoiceCallInterruptMode.AUTO -> true
        VoiceCallInterruptMode.HEADPHONES_ONLY -> route.isHeadworn
        VoiceCallInterruptMode.PUSH_TO_TALK -> false
    }

    /**
     * Short conversational acknowledgements like "嗯" or "好的" should not abort speech
     * or start a redundant model turn.
     */
    fun isLightweightBackchannel(text: String): Boolean {
        val normalized = normalizeDirective(text)
        return normalized.isNotEmpty() && normalized.length <= 8 && normalized in backchannelWords
    }

    /**
     * Explicit interruption commands like "停", "别说了", or "stop".
     */
    fun isExplicitStopCommand(text: String): Boolean {
        val normalized = normalizeDirective(text)
        if (normalized.isEmpty() || normalized.length > 14) return false
        if (normalized in explicitStopWords) return true
        return normalized.startsWith("先别发") ||
            normalized.startsWith("先停") ||
            normalized.startsWith("别说了")
    }

    private fun normalizeDirective(raw: String): String {
        val trimmed = raw.trim { ch ->
            ch.isWhitespace() ||
                Character.getType(ch) in setOf(
                    Character.CONNECTOR_PUNCTUATION.toInt(),
                    Character.DASH_PUNCTUATION.toInt(),
                    Character.START_PUNCTUATION.toInt(),
                    Character.END_PUNCTUATION.toInt(),
                    Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
                    Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                    Character.OTHER_PUNCTUATION.toInt(),
                    Character.OTHER_SYMBOL.toInt(),
                    Character.MATH_SYMBOL.toInt(),
                    Character.MODIFIER_SYMBOL.toInt(),
                )
        }
        return trimmed.lowercase(Locale.ROOT)
    }
}

/**
 * Spoken-style instruction injected into the conversation system prompt while a voice call is active.
 */
object VoiceCallPromptPolicy {
    private const val deliveryRule = "需要把查到的资料、链接、代码、图文、表格或长清单留给用户在屏幕上查看，或用户明确要求“放到对话里”时，必须按当前通道规则调用 send_to_chat（或经主脑委派）真实写入主对话流，收到 visible=true 后才简短口播告知已发送；严禁未实际发送就口头声称已放到对话里。"
    const val writtenDeliveryPrompt = "本轮处于语音通话中。口播部分自然简洁，不念出 Markdown 排版符号与裸网址。$deliveryRule 调用 send_to_chat(content, title?) 时保留完整内容。本轮该工具只接受文字和 Markdown，不接受 path 或 paths，不能把本地文件路径当作附件发出。失败时如实说明。"


    val spokenStylePrompt: String = """
        【语音通话模式（仅本通电话生效）】
        你正在与用户进行实时语音通话。请遵守以下口语交流与双轨交付规则：
        1. 口播部分自然简洁，不念出 Markdown 排版符号与裸网址。
        2. 普通通话先直接给核心结论，控制在 1 到 3 句短话内。$COMPANION_STYLE
        3. 双轨交付：$deliveryRule
        4. 看图与查相册：用户口头要求看刚截的图、相册最新照片或刚发的照片时，先使用 media_search 和 view_image 真实查看后再口语回答，绝不凭空臆测。
        5. 区分停顿指令与轻附和：若用户明确说“停”“别说了”“取消”，立即停止当前回复或任务并简短确认；若仅是“嗯”“好的”等短附和，保持自然节奏，不要当成打断或新需求追问。
    """.trimIndent()
}

/**
 * Process-wide tracker for conversations currently in an active voice call,
 * allowing prompt assembly to inject [VoiceCallPromptPolicy.writtenDeliveryPrompt] only while live.
 */
object VoiceCallRuntimeRegistry {
    private val companionCalls = ConcurrentHashMap.newKeySet<String>()

    internal fun setCompanion(callId: String, enabled: Boolean) {
        if (enabled) companionCalls.add(callId) else companionCalls.remove(callId)
    }

    internal fun companionActive(callId: String?) = callId != null && callId in companionCalls

    private val activeConversations = ConcurrentHashMap.newKeySet<String>()
    private val deliveries = ConcurrentHashMap<kotlin.uuid.Uuid, VoiceChatDelivery>()

    internal fun bind(delivery: VoiceChatDelivery) {
        if (isActive(delivery.conversationId.toString())) deliveries[delivery.conversationId] = delivery
    }

    internal fun deliveryFor(id: kotlin.uuid.Uuid): VoiceChatDelivery? = deliveries[id]

    private val anonymousCount = AtomicInteger(0)

    val hasActiveCall: Boolean
        get() = activeConversations.isNotEmpty() || anonymousCount.get() > 0

    fun activate(conversationId: String?) {
        val key = conversationId?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (key != null) {
            activeConversations.add(key)
        } else {
            anonymousCount.incrementAndGet()
        }
        app.amber.feature.ui.components.media.ChatMediaPlayback.stopActive()
    }

    fun deactivate(conversationId: String?) {
        val key = conversationId?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (key != null) {
            activeConversations.remove(key)
            kotlin.uuid.Uuid.parseOrNull(key)?.let { deliveries.remove(it) }
        } else {
            anonymousCount.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        }
    }

    fun isActive(conversationId: String?): Boolean {
        val key = conversationId?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        return if (key != null) key in activeConversations else anonymousCount.get() > 0
    }

    fun resetForTesting() {
        companionCalls.clear()
        activeConversations.clear()
        deliveries.clear()
        anonymousCount.set(0)
    }
}

data class VoicePlaybackFrames(val played: Long, val received: Long)

/** Realtime providers have no sentence timestamps. Estimate within this reply only. */
internal class RealtimeSentenceProgress(private val start: Long) {
    private var lines = emptyList<String>()
    private var index = 0
    private var end: Long? = null

    fun update(text: String, frames: VoicePlaybackFrames?, complete: Boolean = false): VoiceSentence? {
        lines = voiceSentences(text)
        if (complete) end = frames?.received ?: start
        return current(frames)
    }

    fun current(frames: VoicePlaybackFrames?): VoiceSentence? {
        if (lines.isEmpty()) return null
        val received = end ?: frames?.received ?: start
        if (frames == null || frames.played < start || frames.played >= received || frames.received < received) {
            if (end != null) return null
            index = lines.lastIndex
        } else {
            var offset = lines.sumOf { it.length }.toLong() * (frames.played - start) / (received - start)
            val next = lines.indexOfFirst {
                offset -= it.length
                offset < 0
            }
            // Growing transcript/audio buffers must never pull the highlight backwards.
            index = maxOf(index, next).coerceAtMost(lines.lastIndex)
        }
        return VoiceSentence(index, lines[index])
    }
}

data class VoiceCallTransportCallbacks(
    val onAssistantTextDelta: (String) -> Unit,
    val onAssistantTurnCompleted: () -> Unit,
    val onAssistantTurnFailed: (String) -> Unit,
    val onStatusChanged: (statusLine: String?, isActing: Boolean) -> Unit,
    val onUserTranscriptDelta: ((String) -> Unit)? = null,
    val onUserTurnCompleted: ((String) -> Unit)? = null,
    val onAssistantTranscriptCompleted: ((String) -> Unit)? = null,
    val onRealtimePhaseChanged: ((VoiceCallPhase) -> Unit)? = null,
    val onAudioLevelsChanged: ((inputLevel: Float, outputLevel: Float) -> Unit)? = null,
    val onAudioRouteChanged: ((VoiceAudioRoute) -> Unit)? = null,
    val onConnectionClosed: ((CodexRealtimeException.Disconnected) -> Unit)? = null,
    val onDelegationStarted: ((itemId: String) -> Unit)? = null,
    val onDelegationFinished: ((itemId: String, producedVisibleTimelineReply: Boolean) -> Unit)? = null,
    val onRealtimeOutputFinished: (() -> Unit)? = null,
    val onCaptionPreview: ((user: Boolean, text: String) -> Unit)? = null,
    /** Persist a partial caption without running spoken commands or approvals. */
    val onCaptionSaved: ((user: Boolean, text: String) -> Unit)? = null,
    val onSessionEnded: (() -> Unit)? = null,
)

interface VoiceCallTransport {
    val transportName: String
    val handlesFullDuplexAudio: Boolean get() = false

    fun attach(callbacks: VoiceCallTransportCallbacks)
    suspend fun start() {}
    suspend fun submitUserUtterance(text: String)
    suspend fun injectContext(
        text: String,
        channel: CodexRealtimeContextAppendChannel? = null,
    ) {}
    fun setInputMuted(muted: Boolean) {}
    fun setRemoteVolume(value: Double) {}
    fun toggleSpeakerRoute() {}
    fun interruptPlayback() {}
    fun cancelCurrentTurn()
    fun stop(cancelMainBrainTurn: Boolean = true)
}

/**
 * Shared contract for full-duplex realtime voice transports (Codex Realtime & Gemini Live)
 * so [VoiceCallSessionManager] reuses approval guards and reconnect delegation carry-over uniformly.
 */
internal interface RealtimeDelegationTransport : VoiceCallTransport {
    val playbackFrames: VoicePlaybackFrames?
    val isAssistantOutputActive: Boolean
    fun takeDelegationForReconnect(): CodexRealtimeDelegationCarryOver?
    fun adoptDelegationFromReconnect(carryOver: CodexRealtimeDelegationCarryOver)
}

object VoiceCallSummaryFormatter {
    fun formatDuration(seconds: Int): String {
        val safe = seconds.coerceAtLeast(0)
        return String.format(Locale.US, "%02d:%02d", safe / 60, safe % 60)
    }

    fun timelineSummaryText(durationSeconds: Int): String =
        "📞 语音通话 · ${formatDuration(durationSeconds)}"
}
