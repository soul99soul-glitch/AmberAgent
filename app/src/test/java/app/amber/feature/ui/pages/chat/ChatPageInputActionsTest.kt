package app.amber.feature.ui.pages.chat

import android.app.Application
import android.net.Uri
import app.amber.agent.R
import app.amber.ai.provider.Modality
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.provider.ProviderCatalog
import app.amber.core.ai.vision.ImageAttachmentStrings
import app.amber.core.ai.vision.ImageAttachmentValidator
import app.amber.core.settings.Settings
import app.amber.review.ReflectionFixture
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import app.amber.core.service.PendingUserMessageMode
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.ui.components.ai.ChatInputSubmissionOwner
import app.amber.feature.ui.hooks.ChatInputAttachmentKind
import app.amber.feature.ui.hooks.ChatInputState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatPageInputActionsTest {
    @Test
    fun specialistStageSendsLocallyWithEitherRemoteHostSelectedForMain() {
        val bot = SpecialistBot(id = "specialist", name = "Specialist", conversationId = Uuid.random().toString())
        for (selectedRole in GatewayEndpointRole.entries) {
            assertEquals(null, stageDialogueRole(selectedRole, bot))
            assertEquals(selectedRole, stageDialogueRole(selectedRole, null))
        }
        assertEquals(null, stageDialogueRole(null, null))
    }

    @Test
    fun editingWithCloudOrMacSelectedChecksTheLocalModelsVideoSupport() = runBlocking {
        val model = Model(modelId = "text-only", inputModalities = listOf(Modality.TEXT))
        val settings = Settings(providers = listOf(ProviderSetting.Google().addModel(model)), chatModelId = model.id)
        val catalog = ReflectionFixture.allocate<ProviderCatalog>()
        val input = ChatInputState()
        val video = UIMessagePart.Video("data:video/mp4;base64,AQID", mime = "video/mp4")
        suspend fun issue(role: GatewayEndpointRole) = ImageAttachmentValidator.firstBlockingIssueForSend(
            listOf(video), settings, catalog, isCloudOrMacTarget = usesRemoteAttachmentValidation(role, input),
        )

        assertFalse(usesRemoteAttachmentValidation(null, input))
        for (role in GatewayEndpointRole.entries) {
            assertEquals(null, issue(role))
            input.editingMessage = Uuid.random()
            assertEquals(ImageAttachmentStrings.english().mediaModelMissingVideo, issue(role)?.message)
            input.clearInput()
            assertTrue(usesRemoteAttachmentValidation(role, input))
        }
    }

    @Test
    fun unresolvedEditShowsImportFeedbackBeforeEmptyOrModelGateForBothActions() = runBlocking {
        val input = ChatInputState().apply { bindToConversation("conversation-a") }
        val messageId = Uuid.random()
        input.editingMessage = messageId
        val attachment = requireNotNull(input.beginAttachmentImport(
            conversationId = "conversation-a",
            sourceUri = Uri.parse("content://picked/pending-image"),
            displayName = "pending.png",
            mimeType = "image/png",
            kind = ChatInputAttachmentKind.IMAGE,
        ))
        val errors = mutableListOf<Int>()
        var edits = 0
        val actions = actions(input, errors) { _, _, _ -> edits++; true }

        actions.confirmEdit(false) { error("save-only must work offline") }
        actions.confirmEdit(true) { error("must fail before validation") }
        assertEquals(listOf(R.string.parity_attachment_importing, R.string.parity_attachment_importing), errors)
        assertTrue(input.failAttachmentImport("conversation-a", attachment.id, "copy failed"))
        actions.confirmEdit(false) { error("save-only must work offline") }
        actions.confirmEdit(true) { error("must fail before validation") }

        assertEquals(listOf(
            R.string.parity_attachment_importing,
            R.string.parity_attachment_importing,
            R.string.parity_attachment_import_failed_short,
            R.string.parity_attachment_import_failed_short,
        ), errors)
        assertEquals(0, edits)
        assertEquals(messageId, input.editingMessage)
        assertEquals(attachment.id, input.attachmentImports.single().id)
    }

    @Test
    fun savingAnEditNeedsNoModelButRegeneratingRetainsTheRejectedDraft() = runBlocking {
        val input = ChatInputState().apply {
            bindToConversation("conversation-a")
            setMessageText("edited draft")
            editingMessage = Uuid.random()
        }
        val messageId = requireNotNull(input.editingMessage)
        val errors = mutableListOf<Int>()
        val edits = mutableListOf<Triple<List<UIMessagePart>, Uuid, Boolean>>()
        val actions = actions(input, errors) { parts, id, regenerate ->
            edits += Triple(parts, id, regenerate)
            true
        }

        actions.confirmEdit(true) { error("must fail before validation") }
        assertEquals(listOf(R.string.chat_setup_missing_model), errors)
        assertTrue(edits.isEmpty())
        assertEquals("edited draft", input.textContent.text.toString())
        assertEquals(messageId, input.editingMessage)

        actions.confirmEdit(false) { error("save-only must work offline") }
        assertEquals(listOf(Triple(listOf(UIMessagePart.Text("edited draft")), messageId, false)), edits)
        assertTrue(input.isEmpty())
    }

    @Test
    fun editedMediaUsesSendValidationAndOnlyConsumesTheAcceptedSnapshot() = runBlocking {
        val input = ChatInputState().apply {
            bindToConversation("conversation-a")
            editingMessage = Uuid.random()
            setContents(listOf(UIMessagePart.Text("draft"), UIMessagePart.Video("file:///missing.mp4")))
        }
        val original = input.getContents()
        val target = input.editingMessage
        var edits = 0
        val admitted = CompletableDeferred<Boolean>()
        val actions = ChatPageInputActions(
            input = input, submission = ChatInputSubmissionOwner(input), configurationIssue = null,
            generating = false, conversationId = "conversation-a",
            showError = { error("unexpected error") }, sendMessage = { _, _, _, _, _ -> error("new send") },
            editMessage = { parts, id, _ ->
                assertEquals(original, parts)
                assertEquals(target, id)
                edits++
                admitted.await()
            },
        )
        actions.confirmEdit(true) { parts ->
            ImageAttachmentValidator.firstBlockingIssueForSend(
                parts, Settings(), ReflectionFixture.allocate<ProviderCatalog>(),
            ) == null
        }
        assertEquals(0, edits)
        assertEquals(original, input.getContents())
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            actions.confirmEdit(true) { true }
        }
        assertEquals(1, edits)
        assertEquals(original, input.getContents())
        actions.confirmEdit(false) { error("already saving") }
        admitted.complete(false)
        pending.await()
        assertEquals(1, edits)
        assertEquals(original, input.getContents())
        assertEquals(target, input.editingMessage)
    }

    @Test
    fun formerDeepReadCommandRequiresChatModelForSendAndEdit() = runBlocking {
        val input = ChatInputState().apply { bindToConversation("conversation-a") }
        val errors = mutableListOf<Int>()
        var sends = 0
        var edits = 0
        val actions = ChatPageInputActions(
            input = input,
            submission = ChatInputSubmissionOwner(input),
            configurationIssue = ChatConfigurationIssue.MissingModel,
            generating = false,
            showError = { errors += it },
            sendMessage = { _, answer, mode, _, _ ->
                assertTrue(answer)
                assertEquals(PendingUserMessageMode.FOLLOWUP, mode)
                sends++
                CompletableDeferred(true)
            },
            editMessage = { _, _, _ -> edits++; true },
        )
        val parts = listOf(UIMessagePart.Text("/deepread https://example.org/article"))

        assertFalse(actions.send(PendingUserMessageMode.FOLLOWUP, parts, null))
        assertFalse(actions.send(PendingUserMessageMode.FOLLOWUP, parts, Uuid.random()))
        assertEquals(0, sends)
        assertEquals(0, edits)
        assertEquals(List(2) { R.string.chat_setup_missing_model }, errors)
    }

    private fun actions(
        input: ChatInputState,
        errors: MutableList<Int>,
        edit: suspend (List<UIMessagePart>, Uuid, Boolean) -> Boolean,
    ) = ChatPageInputActions(
        conversationId = "conversation-a",
        input = input,
        submission = ChatInputSubmissionOwner(input),
        configurationIssue = ChatConfigurationIssue.MissingModel,
        generating = false,
        showError = { errors += it },
        sendMessage = { _, _, _, _, _ -> error("Edit confirmation must not submit a new message") },
        editMessage = edit,
    )
}
