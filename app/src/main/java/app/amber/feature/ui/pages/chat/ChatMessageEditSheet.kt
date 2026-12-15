package app.amber.feature.ui.pages.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.amber.agent.R
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.isEmptyInputMessage
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Paperclip
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.uuid.Uuid

internal const val CHAT_MESSAGE_EDIT_SHEET_TAG = "chat-message-edit-sheet"
internal const val CHAT_MESSAGE_EDIT_INPUT_TAG = "chat-message-edit-input"
internal const val CHAT_MESSAGE_EDIT_CANCEL_TAG = "chat-message-edit-cancel"
internal const val CHAT_MESSAGE_EDIT_SAVE_ONLY_TAG = "chat-message-edit-save-only"
internal const val CHAT_MESSAGE_EDIT_SAVE_REGEN_TAG = "chat-message-edit-save-regenerate"
internal const val CHAT_MESSAGE_EDIT_STATUS_TAG = "chat-message-edit-status"
internal const val CHAT_MESSAGE_EDIT_ATTACHMENTS_TAG = "chat-message-edit-attachments"

@Immutable
internal data class ChatMessageEditDraft(
    val conversationId: String,
    val messageId: Uuid,
    val originalParts: List<UIMessagePart>,
    val initialText: String,
) {
    val preservedAttachments: List<UIMessagePart>
        get() = originalParts.filter { it !is UIMessagePart.Text }

    /**
     * Reconstructs message parts with the edited text while preserving reading order,
     * earlier text segments, and every original non-text attachment untouched.
     */
    fun buildEditedParts(editedText: String): List<UIMessagePart> {
        val editedTextIndex = originalParts.indexOfLast { it is UIMessagePart.Text }
        val merged = mutableListOf<UIMessagePart>()
        if (editedTextIndex < 0 && editedText.isNotBlank()) {
            merged.add(UIMessagePart.Text(editedText))
        }
        originalParts.forEachIndexed { index, part ->
            if (index == editedTextIndex) {
                merged.add(UIMessagePart.Text(editedText))
            } else {
                merged.add(part)
            }
        }
        return merged
    }

    companion object {
        fun fromMessage(conversationId: String, message: UIMessage): ChatMessageEditDraft {
            val lastTextIndex = message.parts.indexOfLast { it is UIMessagePart.Text }
            val text = if (lastTextIndex >= 0) {
                (message.parts[lastTextIndex] as UIMessagePart.Text).text
            } else {
                ""
            }
            return ChatMessageEditDraft(
                conversationId = conversationId,
                messageId = message.id,
                originalParts = message.parts,
                initialText = text,
            )
        }
    }
}

internal sealed interface ChatMessageEditSubmitResult {
    data object Saved : ChatMessageEditSubmitResult
    data object Busy : ChatMessageEditSubmitResult
    data class Rejected(val message: String) : ChatMessageEditSubmitResult
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatMessageEditSheet(
    draft: ChatMessageEditDraft,
    generating: Boolean,
    submitting: Boolean,
    onSubmit: suspend (editedText: String, regenerate: Boolean) -> ChatMessageEditSubmitResult,
    onDismiss: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.bg,
        contentColor = tokens.ink,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            BottomSheetDefaults.DragHandle(
                color = tokens.ink4.copy(alpha = 0.45f),
            )
        },
    ) {
        ChatMessageEditSheetContent(
            draft = draft,
            generating = generating,
            submitting = submitting,
            onSubmit = onSubmit,
            onDismiss = onDismiss,
        )
    }
}

@Composable
internal fun ChatMessageEditSheetContent(
    draft: ChatMessageEditDraft,
    generating: Boolean,
    submitting: Boolean,
    onSubmit: suspend (editedText: String, regenerate: Boolean) -> ChatMessageEditSubmitResult,
    onDismiss: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val scope = rememberCoroutineScope()
    val focusRequester = remember(draft.conversationId, draft.messageId) { FocusRequester() }
    val textState = remember(draft.conversationId, draft.messageId) {
        TextFieldState(
            initialText = draft.initialText,
            initialSelection = TextRange(draft.initialText.length),
        )
    }
    var errorMessage by remember(draft.conversationId, draft.messageId) { mutableStateOf<String?>(null) }

    LaunchedEffect(draft.conversationId, draft.messageId) {
        delay(80)
        runCatching { focusRequester.requestFocus() }
    }

    LaunchedEffect(textState) {
        snapshotFlow { textState.text.toString() }
            .distinctUntilChanged()
            .drop(1)
            .collect {
                if (errorMessage != null) errorMessage = null
            }
    }

    val currentText = textState.text.toString()
    val hasEditableContent = remember(draft, currentText) {
        !draft.buildEditedParts(currentText).isEmptyInputMessage()
    }
    val canSubmit = !generating && !submitting && hasEditableContent

    fun submit(regenerate: Boolean) {
        if (!canSubmit) return
        errorMessage = null
        val snapshotText = textState.text.toString()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            when (val result = onSubmit(snapshotText, regenerate)) {
                ChatMessageEditSubmitResult.Saved -> onDismiss()
                ChatMessageEditSubmitResult.Busy -> Unit
                is ChatMessageEditSubmitResult.Rejected -> {
                    errorMessage = result.message
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .testTag(CHAT_MESSAGE_EDIT_SHEET_TAG)
            .fillMaxWidth()
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ChatMessageEditHeader(
            onCancel = onDismiss,
            primaryEnabled = canSubmit,
            submitting = submitting,
            onPrimaryClick = { submit(regenerate = true) },
        )

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = tokens.surface,
            border = BorderStroke(
                width = 0.75.dp,
                color = if (errorMessage != null) {
                    MaterialTheme.colorScheme.error.copy(alpha = 0.65f)
                } else {
                    tokens.line
                },
            ),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                BasicTextField(
                    state = textState,
                    modifier = Modifier
                        .testTag(CHAT_MESSAGE_EDIT_INPUT_TAG)
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                    textStyle = type.body.copy(
                        color = tokens.ink,
                        fontSize = 15.5.sp,
                        lineHeight = 23.sp,
                    ),
                    cursorBrush = SolidColor(tokens.accent),
                    lineLimits = TextFieldLineLimits.MultiLine(
                        minHeightInLines = 3,
                        maxHeightInLines = 10,
                    ),
                    decorator = { innerTextField ->
                        Box(modifier = Modifier.fillMaxWidth()) {
                            if (currentText.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.chat_message_edit_placeholder),
                                    style = type.body.copy(
                                        color = tokens.ink4,
                                        fontSize = 15.5.sp,
                                        lineHeight = 23.sp,
                                    ),
                                )
                            }
                            innerTextField()
                        }
                    },
                )
            }
        }

        if (draft.preservedAttachments.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .testTag(CHAT_MESSAGE_EDIT_ATTACHMENTS_TAG)
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Lucide.Paperclip,
                    contentDescription = null,
                    tint = tokens.ink3,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = stringResource(
                        R.string.chat_message_edit_preserved_attachments,
                        draft.preservedAttachments.size,
                    ),
                    style = type.secondary,
                    color = tokens.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val statusText = when {
                generating -> stringResource(R.string.chat_page_edit_generating)
                errorMessage != null -> errorMessage
                else -> null
            }
            if (statusText != null) {
                Text(
                    text = statusText,
                    style = type.secondary,
                    color = if (generating) tokens.ink3 else MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .testTag(CHAT_MESSAGE_EDIT_STATUS_TAG)
                        .weight(1f),
                )
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }

            TextButton(
                onClick = { submit(regenerate = false) },
                enabled = canSubmit,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.testTag(CHAT_MESSAGE_EDIT_SAVE_ONLY_TAG),
            ) {
                Text(
                    text = stringResource(R.string.chat_page_save_only),
                    style = type.body.copy(
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = if (canSubmit) tokens.ink2 else tokens.ink4,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ChatMessageEditHeader(
    onCancel: () -> Unit,
    primaryEnabled: Boolean,
    submitting: Boolean,
    onPrimaryClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val type = LocalAmberType.current
    val primaryContainer = if (primaryEnabled) tokens.accent else tokens.surface2
    val primaryContent = if (primaryEnabled) tokens.accentInk else tokens.ink4

    ChatMessageEditHeaderLayout(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 40.dp),
        left = {
            TextButton(
                onClick = onCancel,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                modifier = Modifier.testTag(CHAT_MESSAGE_EDIT_CANCEL_TAG),
            ) {
                Text(
                    text = stringResource(R.string.chat_page_cancel),
                    style = type.body.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Normal,
                    ),
                    color = tokens.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        center = {
            Text(
                text = stringResource(R.string.chat_message_edit_title),
                style = type.screenTitle.copy(
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = tokens.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        right = {
            Box(
                modifier = Modifier
                    .testTag(CHAT_MESSAGE_EDIT_SAVE_REGEN_TAG)
                    .clip(CircleShape)
                    .background(primaryContainer)
                    .clickable(
                        enabled = primaryEnabled,
                        role = Role.Button,
                        onClick = onPrimaryClick,
                    )
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (submitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = primaryContent,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.chat_page_save_and_regenerate),
                        style = type.body.copy(
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = primaryContent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
    )
}

/**
 * Places the title at the true horizontal center whenever it fits between the leading
 * and trailing actions, and clamps cleanly without overlap on narrower screens or longer locales.
 */
@Composable
private fun ChatMessageEditHeaderLayout(
    modifier: Modifier = Modifier,
    left: @Composable () -> Unit,
    center: @Composable () -> Unit,
    right: @Composable () -> Unit,
) {
    Layout(
        modifier = modifier,
        content = {
            left()
            center()
            right()
        },
    ) { measurables, constraints ->
        val gapPx = 8.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val leftPlaceable = measurables[0].measure(loose)
        val rightPlaceable = measurables[2].measure(
            loose.copy(maxWidth = (constraints.maxWidth - leftPlaceable.width - gapPx).coerceAtLeast(0)),
        )
        val centerMaxWidth = (constraints.maxWidth - leftPlaceable.width - rightPlaceable.width - gapPx * 2)
            .coerceAtLeast(0)
        val centerPlaceable = measurables[1].measure(
            Constraints(
                minWidth = 0,
                maxWidth = centerMaxWidth,
                minHeight = 0,
                maxHeight = loose.maxHeight,
            ),
        )
        val height = max(
            constraints.minHeight,
            max(leftPlaceable.height, max(centerPlaceable.height, rightPlaceable.height)),
        )
        val width = constraints.maxWidth
        val idealCenterX = (width - centerPlaceable.width) / 2
        val minCenterX = leftPlaceable.width + gapPx
        val maxCenterX = (width - rightPlaceable.width - gapPx - centerPlaceable.width).coerceAtLeast(minCenterX)
        val centerX = idealCenterX.coerceIn(minCenterX, maxCenterX)

        layout(width, height) {
            leftPlaceable.placeRelative(0, (height - leftPlaceable.height) / 2)
            centerPlaceable.placeRelative(centerX, (height - centerPlaceable.height) / 2)
            rightPlaceable.placeRelative(width - rightPlaceable.width, (height - rightPlaceable.height) / 2)
        }
    }
}
