package app.amber.feature.macgateway

import app.amber.ai.ui.UIMessagePart
import app.amber.feature.voice.voiceClip
import app.amber.feature.voice.voiceOrNull
import kotlinx.serialization.Serializable

@Serializable
data class CloudVoiceMessage(
    val version: String = "",
    val transcript: String = "",
    val estimatedDurationSeconds: Double? = null,
    val maxDurationSeconds: Int = 60,
    val audioAttachmentId: String? = null,
    val pureVoice: Boolean = false,
)

internal fun CloudDialogueEvent.voicePayload() = voiceMessage?.takeIf {
    kind in setOf("assistant_reply", "task_result", "proactive_message") &&
        it.version == "voice-msg-v1" && it.transcript.isNotBlank()
}

internal fun CloudDialogueEvent.shouldReadTaskVoice(live: Boolean, inCall: Boolean): Boolean =
    live && !inCall && kind == "task_result" && voicePayload() != null

internal suspend fun CloudDialogueEvent.projectVoice(
    parts: List<UIMessagePart>,
    render: suspend (String, UIMessagePart.Audio?) -> UIMessagePart.Audio?,
): List<UIMessagePart> {
    val voice = voicePayload() ?: return parts
    val id = voice.audioAttachmentId?.takeIf { it.isNotBlank() }
    val index = if (id == null) -1 else attachments.orEmpty().indexOfFirst { it.relayId == id }
    val attached = parts.getOrNull(index) as? UIMessagePart.Audio
    if (id != null && attached == null) return parts
    val clip = voiceOrNull { render(voice.transcript, attached) }
    return parts.filterIndexed { i, _ -> i != index } + listOfNotNull(clip)
}

internal fun CloudDialogueEvent.voiceText(parts: List<UIMessagePart>): String {
    val voice = voicePayload() ?: return text
    val sent = parts.any { it is UIMessagePart.Audio && it.voiceClip() != null }
    return when {
        sent && voice.pureVoice && text.trim() == voice.transcript.trim() -> ""
        sent || text.contains(voice.transcript) -> text
        else -> listOf(text, voice.transcript).filter { it.isNotBlank() }.joinToString("\n")
    }
}
