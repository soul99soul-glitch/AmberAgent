package app.amber.feature.ui.components.ai

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isEmptyInputMessage
import app.amber.feature.ui.pages.chat.ChatReplyDraft
import app.amber.feature.ui.hooks.ChatInputState
import app.amber.feature.ui.hooks.ChatInputSubmissionSnapshot
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.uuid.Uuid

/** Owns one composer submission while image validation can suspend. Called on the UI dispatcher. */
internal class ChatInputSubmissionOwner(private val input: ChatInputState) {
    private var inFlight by mutableStateOf<ChatInputSubmissionSnapshot?>(null)

    val isSubmittingEdit: Boolean get() = inFlight?.editingMessage != null

    fun canRemoveAttachment(part: UIMessagePart): Boolean {
        val snapshot = inFlight ?: return true
        return snapshot.editingMessage == null || part !in snapshot.parts
    }

    suspend fun confirmEdit(
        conversationId: String,
        regenerate: Boolean,
        validate: suspend (List<UIMessagePart>) -> Boolean,
        send: suspend (parts: List<UIMessagePart>, messageId: Uuid, regenerate: Boolean) -> Boolean,
    ): Boolean = submit(
        conversationId = conversationId,
        validate = { parts -> !parts.isEmptyInputMessage() && (!regenerate || validate(parts)) },
    ) { parts, messageId, _ ->
        messageId != null && send(parts, messageId, regenerate)
    }

    fun sendWidgetAction(
        parts: List<UIMessagePart>,
        send: (List<UIMessagePart>) -> Boolean,
    ): Boolean {
        return send(parts)
    }

    suspend fun submit(
        conversationId: String,
        validate: suspend (List<UIMessagePart>) -> Boolean,
        send: suspend (parts: List<UIMessagePart>, editingMessageId: Uuid?, replyDraft: ChatReplyDraft?) -> Boolean,
    ): Boolean {
        if (inFlight != null || !input.isCurrentConversation(conversationId)) return false
        currentCoroutineContext().ensureActive()
        if (input.hasUnresolvedAttachmentImports()) return false
        val snapshot = input.captureSubmission() ?: return false
        inFlight = snapshot
        return try {
            if (!validate(snapshot.parts)) return false
            currentCoroutineContext().ensureActive()
            if (!input.canSubmitCapturedAttachments(snapshot)) return false
            // The selected target may have been deleted or explicitly removed during validation.
            if (snapshot.replyDraft != null && input.replyDraft != snapshot.replyDraft) return false

            val accepted = send(snapshot.parts, snapshot.editingMessage, snapshot.replyDraft)
            if (accepted) input.consumeAcceptedSubmission(snapshot)
            accepted
        } finally {
            inFlight = null
        }
    }
}
