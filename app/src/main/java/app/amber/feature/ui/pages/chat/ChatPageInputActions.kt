package app.amber.feature.ui.pages.chat

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.amber.agent.R
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isEmptyInputMessage
import app.amber.core.service.PendingUserMessageMode
import app.amber.feature.ui.components.ai.ChatInputSubmissionOwner
import app.amber.feature.ui.hooks.ChatInputAttachmentImportStatus
import app.amber.feature.ui.hooks.ChatInputState
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlin.uuid.Uuid

/** Pure admission rule for whether a submitted message may arm a send stage. */
internal fun shouldTriggerSendStage(
    editingMessage: Uuid?,
    queueMode: PendingUserMessageMode,
    generating: Boolean,
    followupTargetActive: Boolean,
): Boolean = editingMessage == null &&
    queueMode != PendingUserMessageMode.STEER &&
    !generating &&
    !followupTargetActive

/** Page-level admission and edit actions; the composer retains its one submission owner. */
@Stable
internal class ChatPageInputActions(
    private val input: ChatInputState,
    private val submission: ChatInputSubmissionOwner,
    private var configurationIssue: ChatConfigurationIssue?,
    private var generating: Boolean,
    cloudDialogueMode: Boolean = false,
    private var conversationId: String = "",
    private var sendStage: ChatSendStageState? = null,
    private var isFollowupTargetActive: () -> Boolean = { false },
    private var nextSendRevision: () -> Long = { 1L },
    private var hideKeyboard: () -> Unit = {},
    private var showError: (messageRes: Int) -> Unit,
    private var sendMessage: (parts: List<UIMessagePart>, answer: Boolean, queueMode: PendingUserMessageMode, messageId: Uuid, replyDraft: ChatReplyDraft?) -> Deferred<Boolean>?,
    private var editMessage: suspend (parts: List<UIMessagePart>, messageId: Uuid, regenerate: Boolean) -> Boolean,
) {
    private var cloudDialogueModeState by mutableStateOf(cloudDialogueMode)

    fun update(
        configurationIssue: ChatConfigurationIssue?,
        generating: Boolean,
        cloudDialogueMode: Boolean,
        conversationId: String,
        sendStage: ChatSendStageState?,
        isFollowupTargetActive: () -> Boolean,
        nextSendRevision: () -> Long,
        hideKeyboard: () -> Unit,
        showError: (messageRes: Int) -> Unit,
        sendMessage: (parts: List<UIMessagePart>, answer: Boolean, queueMode: PendingUserMessageMode, messageId: Uuid, replyDraft: ChatReplyDraft?) -> Deferred<Boolean>?,
        editMessage: suspend (parts: List<UIMessagePart>, messageId: Uuid, regenerate: Boolean) -> Boolean,
    ) {
        this.configurationIssue = configurationIssue
        this.generating = generating
        if (this.cloudDialogueModeState != cloudDialogueMode) {
            this.cloudDialogueModeState = cloudDialogueMode
        }
        this.conversationId = conversationId
        this.sendStage = sendStage
        this.isFollowupTargetActive = isFollowupTargetActive
        this.nextSendRevision = nextSendRevision
        this.hideKeyboard = hideKeyboard
        this.showError = showError
        this.sendMessage = sendMessage
        this.editMessage = editMessage
    }

    fun canSendWithoutChatModel(): Boolean = cloudDialogueModeState

    suspend fun confirmEdit(regenerate: Boolean, validate: suspend (List<UIMessagePart>) -> Boolean) {
        val unresolved = input.attachmentImports.firstOrNull {
            it.status != ChatInputAttachmentImportStatus.READY
        }
        if (unresolved != null) {
            showError(if (unresolved.status == ChatInputAttachmentImportStatus.FAILED) {
                R.string.parity_attachment_import_failed_short
            } else {
                R.string.parity_attachment_importing
            })
            return
        }
        val parts = input.getContents()
        if (parts.isEmptyInputMessage()) return
        val issue = configurationIssue
        if (regenerate && issue != null) {
            showError(issue.messageRes)
            return
        }
        submission.confirmEdit(conversationId, regenerate, validate, editMessage)
    }

    suspend fun send(
        queueMode: PendingUserMessageMode,
        parts: List<UIMessagePart>,
        editingMessage: Uuid?,
        replyDraft: ChatReplyDraft? = null,
    ): Boolean {
        if (!checkConfiguration(editingMessage)) return false
        if (editingMessage != null) {
            return editMessage(parts, editingMessage, true)
        }
        val armStage = shouldTriggerSendStage(
            editingMessage = null,
            queueMode = queueMode,
            generating = generating,
            followupTargetActive = isFollowupTargetActive(),
        )
        val messageId = Uuid.random()
        val activeSendStage = sendStage
        val submittedConversation = conversationId
        val submittedToCloud = cloudDialogueModeState
        val submittedRevision = nextSendRevision
        val dismissKeyboard = hideKeyboard
        if (armStage) activeSendStage?.beginLocalAdmission(messageId)
        try {
            val accepted = sendMessage(parts, true, queueMode, messageId, replyDraft)?.await() == true
            if (accepted && armStage && (activeSendStage == null || activeSendStage.admittingMessageId == messageId)) {
                activeSendStage?.onSubmitAccepted(
                    SendStageIntent(
                        host = if (submittedToCloud) "cloud" else "local",
                        conversationId = submittedConversation,
                        sendRevision = submittedRevision(),
                        messageId = messageId,
                    ),
                )
                if (input.isCurrentConversation(submittedConversation) && input.getContents() == parts && input.replyDraft == replyDraft) dismissKeyboard()
            }
            return accepted
        } finally {
            activeSendStage?.endLocalAdmission(messageId)
        }
    }

    suspend fun longSend(
        queueMode: PendingUserMessageMode,
        parts: List<UIMessagePart>,
        editingMessage: Uuid?,
        replyDraft: ChatReplyDraft? = null,
    ): Boolean {
        if (!checkConfiguration(editingMessage)) return false
        return if (editingMessage != null) {
            editMessage(parts, editingMessage, true)
        } else {
            sendMessage(parts, generating && queueMode == PendingUserMessageMode.STEER, queueMode, Uuid.random(), replyDraft)?.await() == true
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun sendSuggestion(suggestion: String): Boolean {
        val text = suggestion.trim()
        if (text.isEmpty()) return false
        val parts = listOf(UIMessagePart.Text(text))
        if (!checkConfiguration(null)) return false
        val armStage = shouldTriggerSendStage(
            editingMessage = null,
            queueMode = PendingUserMessageMode.FOLLOWUP,
            generating = generating,
            followupTargetActive = isFollowupTargetActive(),
        )
        val messageId = Uuid.random()
        val activeSendStage = sendStage
        val submittedConversation = conversationId
        val submittedToCloud = cloudDialogueModeState
        val submittedRevision = nextSendRevision
        val dismissKeyboard = hideKeyboard
        if (armStage) activeSendStage?.beginLocalAdmission(messageId)
        val deferred = sendMessage(parts, true, PendingUserMessageMode.FOLLOWUP, messageId, null)
        if (deferred == null) {
            activeSendStage?.endLocalAdmission(messageId)
            return false
        }
        if (armStage) {
            deferred.invokeOnCompletion { cause ->
                try {
                    val accepted = cause == null &&
                        runCatching { deferred.getCompleted() }.getOrDefault(false)
                    if (accepted && (activeSendStage == null || activeSendStage.admittingMessageId == messageId)) {
                        activeSendStage?.onSubmitAccepted(
                            SendStageIntent(
                                host = if (submittedToCloud) "cloud" else "local",
                                conversationId = submittedConversation,
                                sendRevision = submittedRevision(),
                                messageId = messageId,
                            ),
                        )
                        if (input.isCurrentConversation(submittedConversation)) dismissKeyboard()
                    }
                } finally {
                    activeSendStage?.endLocalAdmission(messageId)
                }
            }
        }
        return true
    }

    fun sendWidgetAction(instruction: String): Boolean {
        val text = instruction.trim()
        if (text.isEmpty()) return false
        val parts = listOf(UIMessagePart.Text(text))
        if (!checkConfiguration(null)) return false
        return submission.sendWidgetAction(parts) { actionParts ->
            sendMessage(actionParts, true, PendingUserMessageMode.FOLLOWUP, Uuid.random(), null) != null
        }
    }

    fun sendGenUiEvent(summaryText: String, eventJson: String): Boolean {
        val text = summaryText.trim()
        if (text.isEmpty() || eventJson.isBlank() || cloudDialogueModeState ||
            !input.isCurrentConversation(conversationId)
        ) return false
        val metadata = kotlinx.serialization.json.buildJsonObject {
            put(
                app.amber.core.ai.generative.GenUiNativeContract.EVENT_METADATA_KEY,
                kotlinx.serialization.json.JsonPrimitive(eventJson),
            )
        }
        val parts = listOf(UIMessagePart.Text(text = text, metadata = metadata))
        if (!checkConfiguration(null)) return false
        return submission.sendWidgetAction(parts) { actionParts ->
            sendMessage(actionParts, true, PendingUserMessageMode.FOLLOWUP, Uuid.random(), null) != null
        }
    }

    private fun checkConfiguration(editingMessage: Uuid?): Boolean {
        val canRouteWithoutChatModel = editingMessage == null && canSendWithoutChatModel()
        val issue = configurationIssue
        if (issue != null && !canRouteWithoutChatModel) {
            showError(issue.messageRes)
            return false
        }
        return true
    }
}
