package app.amber.feature.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class CascadedTranscript(val text: String, val isFinal: Boolean) {
    val decisionText: String? get() = text.trim().takeIf { isFinal && it.isNotEmpty() }

    companion object {
        fun system(result: String?, lastPartial: String): CascadedTranscript {
            val final = result.orEmpty().trim()
            return CascadedTranscript(final.ifEmpty { lastPartial.trim() }, final.isNotEmpty())
        }
    }
}

/**
 * Unified streaming ASR interface for cascaded voice calls, implemented by
 * [AndroidSpeechRecognizerService], [GeminiTranscribeSpeechRecognizer] and [QwenAudio4AsrSpeechRecognizer].
 */
interface CascadedSpeechRecognizer {
    /**
     * Whether this recognizer manages semantic endpointing and final utterance commits internally
     * (e.g., Hybrid VAD + server authoritative finalization) rather than relying on
     * [VoiceCallSessionManager]'s client-side partial timeout fallback.
     */
    val handlesEndpointingInternally: Boolean get() = false

    fun startListening(initiallyPaused: Boolean = false)
    fun pauseListening()
    fun resumeListening()
    fun setEndpointSilenceFloor(ms: Long) {}
    fun commitNow() {}
    fun setAgentSpeaking(speaking: Boolean, allowAutoBargeIn: Boolean) {}
    fun stopAndRelease()
}

/** The platform can finalize and restart before our silence window expires. Only
 * actual text advances the timer. A partial fallback must never approve a tool. */
internal class SystemSpeechEndpoint(
    private val scope: CoroutineScope,
    private val commit: (CascadedTranscript) -> Unit,
) {
    private var timer: Job? = null
    private var prefix = ""
    private var allFinal = true
    private var pending: CascadedTranscript? = null

    fun update(segment: String, final: Boolean?, floorMs: Long): String {
        val text = GeminiTranscribeProtocol.joinTranscriptParts(prefix, segment)
        if (final != null) {
            prefix = text
            allFinal = allFinal && final
        }
        val unchanged = pending?.text == text
        pending = CascadedTranscript(text, final == true && allFinal)
        if (unchanged) return text
        val wait = maxOf(floorMs, VoiceSemanticEndpointingPolicy.recommendedSilenceMs(text))
        timer?.cancel()
        timer = scope.launch {
            delay(wait)
            val result = checkNotNull(pending)
            pending = null
            timer = null
            prefix = ""
            allFinal = true
            commit(result)
        }
        return text
    }

    fun cancel() {
        timer?.cancel()
        pending = null
        timer = null
        prefix = ""
        allFinal = true
    }
}
