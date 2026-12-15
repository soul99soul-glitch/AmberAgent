package app.amber.feature.ui.components.ai

import android.app.Application
import android.net.Uri
import app.amber.ai.core.MessageRole
import app.amber.core.context.quotePreview
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.ui.pages.chat.ChatReplyDraft
import app.amber.feature.ui.hooks.ChatInputAttachmentKind
import app.amber.feature.ui.hooks.ChatInputState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatInputSubmissionOwnerTest {
    private fun input(text: String = "first draft") = ChatInputState().apply {
        bindToConversation("conversation-a")
        setMessageText(text)
    }

    @Test
    fun selectingAnotherQuoteWhileAwaitingAdmissionPreservesTheNewQuote() = runTest {
        val input = input()
        fun quote(id: String) = ChatReplyDraft(
            MessageReplyTo("conversation-a", "local", id), isCloudAnchored = false,
        )
        input.replyDraft = quote("first")
        val admitted = CompletableDeferred<Boolean>()
        val sent = async(start = CoroutineStart.UNDISPATCHED) {
            ChatInputSubmissionOwner(input).submit("conversation-a", validate = { true }) { _, _ ->
                admitted.await()
            }
        }
        input.replyDraft = quote("second")
        admitted.complete(true)

        assertTrue(sent.await())
        assertEquals(quote("second"), input.replyDraft)
        assertEquals("", input.textContent.text.toString())
    }

    @Test
    fun deletedQuoteDuringValidationCancelsAdmissionAndPreservesBody() = runTest {
        val input = input()
        val message = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("private draft")))
        input.replyDraft = ChatReplyDraft.fromMessage("conversation-a", message)
        val ready = CompletableDeferred<Unit>()
        val sent = async(start = CoroutineStart.UNDISPATCHED) {
            ChatInputSubmissionOwner(input).submit("conversation-a", validate = { ready.await(); true }) { _, _ ->
                error("deleted quote reached send")
            }
        }
        input.removeQuoteToDeletedMessage("conversation-a", message)
        ready.complete(Unit)
        assertFalse(sent.await())
        assertNull(input.replyDraft)
        assertEquals("first draft", input.textContent.text.toString())
    }

    @Test
    fun quotePreviewRedactsCredentialsBeforeClippingAndPreservesEmojiBoundaries() {
        fun preview(text: String, size: Int) =
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text))).quotePreview(size)
        assertEquals("OTP ******", preview("OTP 123456", 80))
        assertEquals("a🎉…", preview("a🎉bc", 3))
        assertEquals("a🎉b", preview("a🎉b", 3))
    }

    @Test
    fun secondSendDuringValidationDoesNotValidateOrSubmitAgain() = runTest {
        val input = input()
        val owner = ChatInputSubmissionOwner(input)
        val releaseValidation = CompletableDeferred<Unit>()
        var validations = 0
        var submissions = 0
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            owner.submit(
                conversationId = "conversation-a",
                validate = {
                    validations++
                    releaseValidation.await()
                    true
                },
                send = { _, _ ->
                    submissions++
                    true
                },
            )
        }

        assertEquals(1, validations)
        assertFalse(owner.submit(
            conversationId = "conversation-a",
            validate = {
                validations++
                true
            },
            send = { _, _ ->
                submissions++
                true
            },
        ))
        assertEquals(1, validations)
        assertEquals(0, submissions)

        releaseValidation.complete(Unit)
        assertTrue(first.await())
        assertEquals(1, submissions)
        assertTrue(input.isEmpty())
    }

    @Test
    fun nextDraftTypedDuringValidationIsPreservedWhileTheClickedSnapshotIsSent() = runTest {
        val input = input()
        val owner = ChatInputSubmissionOwner(input)
        val releaseValidation = CompletableDeferred<Unit>()
        var submitted: List<UIMessagePart>? = null
        val sending = async(start = CoroutineStart.UNDISPATCHED) {
            owner.submit(
                conversationId = "conversation-a",
                validate = {
                    releaseValidation.await()
                    true
                },
                send = { parts, _ ->
                    submitted = parts
                    true
                },
            )
        }

        input.setMessageText("next draft")
        releaseValidation.complete(Unit)

        assertTrue(sending.await())
        assertEquals(listOf(UIMessagePart.Text("first draft")), submitted)
        assertEquals("next draft", input.textContent.text.toString())
    }

    @Test
    fun attachmentChosenDuringValidationIsNotDiscardedByThePreviousSubmission() = runTest {
        val input = input()
        val owner = ChatInputSubmissionOwner(input)
        val releaseValidation = CompletableDeferred<Unit>()
        val sending = async(start = CoroutineStart.UNDISPATCHED) {
            owner.submit(
                conversationId = "conversation-a",
                validate = {
                    releaseValidation.await()
                    true
                },
                send = { _, _ -> true },
            )
        }
        val added = input.beginAttachmentImport(
            conversationId = "conversation-a",
            sourceUri = Uri.parse("content://picker/next.pdf"),
            displayName = "next.pdf",
            mimeType = "application/pdf",
            kind = ChatInputAttachmentKind.DOCUMENT,
        )
        assertNotNull(added)

        releaseValidation.complete(Unit)

        assertTrue(sending.await())
        assertEquals(added, input.attachmentImports.single())
        assertTrue(input.hasUnresolvedAttachmentImports())
    }

    @Test
    fun changingConversationDuringValidationPreventsSubmission() = runTest {
        val input = input()
        val owner = ChatInputSubmissionOwner(input)
        val releaseValidation = CompletableDeferred<Unit>()
        var submissions = 0
        val sending = async(start = CoroutineStart.UNDISPATCHED) {
            owner.submit(
                conversationId = "conversation-a",
                validate = {
                    releaseValidation.await()
                    true
                },
                send = { _, _ ->
                    submissions++
                    true
                },
            )
        }

        input.bindToConversation("conversation-b")
        input.setMessageText("conversation b draft")
        releaseValidation.complete(Unit)

        assertFalse(sending.await())
        assertEquals(0, submissions)
        assertEquals("conversation b draft", input.textContent.text.toString())
    }

    @Test
    fun rejectedValidationPreservesInputAndAllowsTheNextSend() = runTest {
        val input = input()
        val owner = ChatInputSubmissionOwner(input)
        var submissions = 0

        assertFalse(owner.submit(
            conversationId = "conversation-a",
            validate = { false },
            send = { _, _ ->
                submissions++
                true
            },
        ))
        assertEquals("first draft", input.textContent.text.toString())
        assertEquals(0, submissions)

        assertTrue(owner.submit(
            conversationId = "conversation-a",
            validate = { true },
            send = { _, _ ->
                submissions++
                true
            },
        ))
        assertEquals(1, submissions)
        assertTrue(input.isEmpty())
    }

    @Test
    fun rejectedSubmissionPreservesInputAndAllowsRetry() = runTest {
        val input = input()
        val owner = ChatInputSubmissionOwner(input)

        assertFalse(owner.submit(
            conversationId = "conversation-a",
            validate = { true },
            send = { _, _ -> false },
        ))
        assertEquals("first draft", input.textContent.text.toString())

        assertTrue(owner.submit(
            conversationId = "conversation-a",
            validate = { true },
            send = { _, _ -> true },
        ))
        assertTrue(input.isEmpty())
    }

    @Test
    fun cancellingSuspendedValidationDoesNotSubmitOrLeaveTheOwnerInFlight() = runTest {
        val input = input()
        val owner = ChatInputSubmissionOwner(input)
        val releaseValidation = CompletableDeferred<Unit>()
        var submissions = 0
        val sending = async(start = CoroutineStart.UNDISPATCHED) {
            owner.submit(
                conversationId = "conversation-a",
                validate = {
                    releaseValidation.await()
                    true
                },
                send = { _, _ ->
                    submissions++
                    true
                },
            )
        }

        sending.cancelAndJoin()
        releaseValidation.complete(Unit)

        assertEquals(0, submissions)
        assertEquals("first draft", input.textContent.text.toString())
        assertTrue(owner.submit(
            conversationId = "conversation-a",
            validate = { true },
            send = { _, _ ->
                submissions++
                true
            },
        ))
        assertEquals(1, submissions)
    }

    @Test
    fun removingTheCapturedAttachmentDuringValidationPreventsSubmissionOfItsDeletedFile() = runTest {
        val input = input()
        val file = File.createTempFile("chat-submit-removed", ".txt").apply { writeText("attachment") }
        try {
            val (importId, part) = addReadyDocument(input, file)
            val owner = ChatInputSubmissionOwner(input)
            val release = CompletableDeferred<Unit>()
            var submitted = false
            val sending = async(start = CoroutineStart.UNDISPATCHED) {
                owner.submit("conversation-a", validate = { release.await(); true }, send = { _, _ ->
                    submitted = true
                    true
                })
            }

            assertEquals(part, input.removeAttachmentImport(importId)?.part)
            // This is the real chip's deletion policy; release the actual file before validation returns.
            assertTrue(input.shouldDeleteFileOnRemove(part))
            assertTrue(file.delete())
            release.complete(Unit)

            assertFalse(sending.await())
            assertFalse(submitted)
            assertEquals("first draft", input.textContent.text.toString())
        } finally {
            file.delete()
        }
    }

    @Test
    fun removingAnUntrackedLocalAttachmentDuringValidationPreventsSendingItsDeletedFile() = runTest {
        val input = input()
        val file = File.createTempFile("chat-submit-untracked", ".txt").apply { writeText("attachment") }
        try {
            val part = UIMessagePart.Document(Uri.fromFile(file).toString(), file.name, "text/plain")
            input.addFiles(listOf(part))
            assertTrue(input.attachmentImports.isEmpty())
            val release = CompletableDeferred<Unit>()
            var submitted = false
            val sending = async(start = CoroutineStart.UNDISPATCHED) {
                ChatInputSubmissionOwner(input).submit(
                    "conversation-a", validate = { release.await(); true },
                    send = { _, _ -> submitted = true; true },
                )
            }
            input.messageContent = input.messageContent.filterNot { it == part }
            assertTrue(input.shouldDeleteFileOnRemove(part))
            assertTrue(file.delete())
            release.complete(Unit)
            assertFalse(sending.await())
            assertFalse(submitted)
            assertEquals("first draft", input.textContent.text.toString())
        } finally {
            file.delete()
        }
    }

    @Test
    fun acceptedSnapshotConsumesItsAttachmentsWhilePreservingLaterTextAndNewAttachments() = runTest {
        val input = input()
        val submittedFile = File.createTempFile("chat-submit-first", ".txt")
        val nextFile = File.createTempFile("chat-submit-next", ".txt")
        try {
            val (_, submittedPart) = addReadyDocument(input, submittedFile)
            val release = CompletableDeferred<Unit>()
            var received: List<UIMessagePart>? = null
            val sending = async(start = CoroutineStart.UNDISPATCHED) {
                ChatInputSubmissionOwner(input).submit(
                    "conversation-a", validate = { release.await(); true },
                    send = { parts, _ -> received = parts; true },
                )
            }
            input.setMessageText("next draft")
            val (nextImport, nextPart) = addReadyDocument(input, nextFile)
            release.complete(Unit)

            assertTrue(sending.await())
            assertEquals(listOf(UIMessagePart.Text("first draft"), submittedPart), received)
            assertEquals(listOf(UIMessagePart.Text("next draft"), nextPart), input.getContents())
            assertEquals(listOf(nextImport), input.attachmentImports.map { it.id })
            assertEquals(listOf(Uri.fromFile(nextFile)), input.drainAttachmentFilesForDiscard())
            assertTrue("Discarding the later draft must leave the submitted file intact", submittedFile.exists())
        } finally {
            submittedFile.delete()
            nextFile.delete()
        }
    }

    @Test
    fun widgetActionSendsAnIndependentInstructionAndPreservesCurrentComposerDraft() {
        val input = input()
        val draftAttachment = UIMessagePart.Document("file:///tmp/draft.pdf", "draft.pdf")
        input.setContents(listOf(UIMessagePart.Text("typing draft"), draftAttachment))
        val action = listOf(UIMessagePart.Text("Explain the chart"))
        var received: List<UIMessagePart>? = null

        assertTrue(ChatInputSubmissionOwner(input).sendWidgetAction(action) { parts ->
            received = parts
            true
        })

        assertEquals(action, received)
        assertEquals(listOf(UIMessagePart.Text("typing draft"), draftAttachment), input.getContents())
    }

    private fun addReadyDocument(input: ChatInputState, file: File): Pair<String, UIMessagePart.Document> {
        val import = input.beginAttachmentImport(
            "conversation-a", Uri.parse("content://picker/${file.name}"), file.name,
            "text/plain", ChatInputAttachmentKind.DOCUMENT,
        )!!
        val part = UIMessagePart.Document(Uri.fromFile(file).toString(), file.name, "text/plain")
        assertTrue(input.completeAttachmentImport("conversation-a", import.id, part, file.length()))
        return import.id to part
    }
}
