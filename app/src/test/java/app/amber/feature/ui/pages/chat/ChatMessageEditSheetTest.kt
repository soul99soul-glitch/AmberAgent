package app.amber.feature.ui.pages.chat

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.ui.theme.AmberBase
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import app.amber.feature.ui.theme.baseTokens
import app.amber.feature.ui.theme.defaultAmberTextStyles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatMessageEditSheetTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun draftPreservesAttachmentsWhenEditingAttachmentOnlyMessage() {
        val image = UIMessagePart.Image("file:///tmp/original.png")
        val audio = UIMessagePart.Audio("file:///tmp/voice.m4a", "voice.m4a", "audio/mp4")
        val msg = UIMessage(role = MessageRole.USER, parts = listOf(image, audio))

        val draft = ChatMessageEditDraft.fromMessage("conv-1", msg)
        assertEquals("", draft.initialText)
        assertEquals(listOf(image, audio), draft.preservedAttachments)

        val edited = draft.buildEditedParts("Please explain these")
        assertEquals(listOf(UIMessagePart.Text("Please explain these"), image, audio), edited)
    }

    @Test
    fun draftUpdatesLastTextPartAndPreservesReadingOrderAndMedia() {
        val firstText = UIMessagePart.Text("earlier text")
        val image = UIMessagePart.Image("file:///tmp/original.png")
        val video = UIMessagePart.Video("file:///tmp/clip.mp4", mime = "video/mp4")
        val msg = UIMessage(
            role = MessageRole.USER,
            parts = listOf(firstText, image, UIMessagePart.Text("last text"), video),
        )

        val draft = ChatMessageEditDraft.fromMessage("conv-1", msg)
        assertEquals("last text", draft.initialText)
        assertEquals(listOf(image, video), draft.preservedAttachments)
        assertEquals(
            listOf(firstText, image, UIMessagePart.Text("edited last text"), video),
            draft.buildEditedParts("edited last text"),
        )
    }

    @Test
    fun sheetSaveAndRegenerateAndSaveOnlySubmitAndDismiss() {
        val submissions = mutableListOf<Pair<String, Boolean>>()
        var dismissals = 0
        var activeDraft by mutableStateOf(
            ChatMessageEditDraft(
                conversationId = "conv-1",
                messageId = Uuid.random(),
                originalParts = listOf(UIMessagePart.Text("original text")),
                initialText = "original text",
            ),
        )

        composeRule.setContent {
            CompositionLocalProvider(
                LocalAmberTokens provides baseTokens(AmberBase.LIGHT),
                LocalAmberType provides defaultAmberTextStyles(),
            ) {
                MaterialTheme {
                    ChatMessageEditSheetContent(
                        draft = activeDraft,
                        generating = false,
                        submitting = false,
                        onSubmit = { text, regenerate ->
                            submissions += text to regenerate
                            ChatMessageEditSubmitResult.Saved
                        },
                        onDismiss = { dismissals++ },
                    )
                }
            }
        }

        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_ATTACHMENTS_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_INPUT_TAG).performTextReplacement("updated text")
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_SAVE_REGEN_TAG).performClick()
        composeRule.waitForIdle()

        assertEquals(listOf("updated text" to true), submissions)
        assertEquals(1, dismissals)

        activeDraft = ChatMessageEditDraft(
            conversationId = "conv-1",
            messageId = Uuid.random(),
            originalParts = listOf(UIMessagePart.Text("second text")),
            initialText = "second text",
        )
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_INPUT_TAG).performTextReplacement("saved only")
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_SAVE_ONLY_TAG).performClick()
        composeRule.waitForIdle()

        assertEquals(listOf("updated text" to true, "saved only" to false), submissions)
        assertEquals(2, dismissals)
    }

    @Test
    fun sheetDisablesSavesWhileGeneratingAndCancelLeavesAttachmentsIntact() {
        val attachmentFile = File.createTempFile("edit-sheet-keep", ".png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        try {
            val image = UIMessagePart.Image(attachmentFile.toURI().toString())
            val draft = ChatMessageEditDraft(
                conversationId = "conv-1",
                messageId = Uuid.random(),
                originalParts = listOf(UIMessagePart.Text("hello"), image),
                initialText = "hello",
            )
            var submits = 0
            var dismissed = 0

            composeRule.setContent {
                CompositionLocalProvider(
                    LocalAmberTokens provides baseTokens(AmberBase.DARK),
                    LocalAmberType provides defaultAmberTextStyles(),
                ) {
                    MaterialTheme {
                        ChatMessageEditSheetContent(
                            draft = draft,
                            generating = true,
                            submitting = false,
                            onSubmit = { _, _ ->
                                submits++
                                ChatMessageEditSubmitResult.Saved
                            },
                            onDismiss = { dismissed++ },
                        )
                    }
                }
            }

            composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_ATTACHMENTS_TAG).assertIsDisplayed()
            composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_STATUS_TAG).assertIsDisplayed()
            composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_SAVE_REGEN_TAG).assertIsNotEnabled()
            composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_SAVE_ONLY_TAG).assertIsNotEnabled()
            composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_CANCEL_TAG).assertIsEnabled().performClick()
            composeRule.waitForIdle()

            assertEquals(0, submits)
            assertEquals(1, dismissed)
            assertTrue("Cancelling edit sheet must never delete original attachment files", attachmentFile.exists())
        } finally {
            attachmentFile.delete()
        }
    }

    @Test
    fun sheetShowsInlineErrorAndPreservesEditedDraftOnFailure() {
        val draft = ChatMessageEditDraft(
            conversationId = "conv-1",
            messageId = Uuid.random(),
            originalParts = listOf(UIMessagePart.Text("before")),
            initialText = "before",
        )
        var dismissed = 0

        composeRule.setContent {
            CompositionLocalProvider(
                LocalAmberTokens provides baseTokens(AmberBase.LIGHT),
                LocalAmberType provides defaultAmberTextStyles(),
            ) {
                MaterialTheme {
                    ChatMessageEditSheetContent(
                        draft = draft,
                        generating = false,
                        submitting = false,
                        onSubmit = { _, _ -> ChatMessageEditSubmitResult.Rejected("当前模型不支持视频附件") },
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }

        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_INPUT_TAG).performTextReplacement("kept draft")
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_SAVE_REGEN_TAG).performClick()
        composeRule.waitForIdle()

        assertEquals(0, dismissed)
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_STATUS_TAG)
            .assertIsDisplayed()
            .assertTextContains("当前模型不支持视频附件")
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_INPUT_TAG)
            .assertTextContains("kept draft")

        // Editing text clears the stale inline error.
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_INPUT_TAG).performTextInput("!")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_STATUS_TAG).assertDoesNotExist()
    }

    @Test
    fun clearingTextDisablesSaveForTextOnlyButKeepsSaveEnabledWhenAttachmentExists() {
        var draft by mutableStateOf(
            ChatMessageEditDraft(
                conversationId = "conv-1",
                messageId = Uuid.random(),
                originalParts = listOf(UIMessagePart.Text("text only")),
                initialText = "text only",
            ),
        )

        composeRule.setContent {
            CompositionLocalProvider(
                LocalAmberTokens provides baseTokens(AmberBase.LIGHT),
                LocalAmberType provides defaultAmberTextStyles(),
            ) {
                MaterialTheme {
                    ChatMessageEditSheetContent(
                        draft = draft,
                        generating = false,
                        submitting = false,
                        onSubmit = { _, _ -> ChatMessageEditSubmitResult.Saved },
                        onDismiss = {},
                    )
                }
            }
        }

        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_INPUT_TAG).performTextClearance()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_SAVE_REGEN_TAG).assertIsNotEnabled()
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_SAVE_ONLY_TAG).assertIsNotEnabled()

        draft = ChatMessageEditDraft(
            conversationId = "conv-1",
            messageId = Uuid.random(),
            originalParts = listOf(UIMessagePart.Text("with image"), UIMessagePart.Image("file:///tmp/a.png")),
            initialText = "with image",
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_INPUT_TAG).performTextClearance()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_SAVE_REGEN_TAG).assertIsEnabled()
        composeRule.onNodeWithTag(CHAT_MESSAGE_EDIT_SAVE_ONLY_TAG).assertIsEnabled()
    }
}
