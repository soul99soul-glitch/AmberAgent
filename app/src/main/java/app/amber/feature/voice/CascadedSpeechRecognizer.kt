package app.amber.feature.voice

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
