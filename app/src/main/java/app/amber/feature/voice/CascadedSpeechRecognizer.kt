package app.amber.feature.voice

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
 * Unified streaming ASR interface for cascaded voice calls, implemented by both
 * [AndroidSpeechRecognizerService] and [GeminiTranscribeSpeechRecognizer].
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
    fun commitNow() {}
    fun setAgentSpeaking(speaking: Boolean, allowAutoBargeIn: Boolean) {}
    fun stopAndRelease()
}
