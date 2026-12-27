package app.amber.feature.ui.pages.chat

import android.app.Application
import app.amber.agent.R
import app.amber.ai.provider.Modality
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.UIMessagePart
import app.amber.core.ai.vision.ImageAttachmentStrings
import app.amber.core.ai.vision.ImageAttachmentValidator
import app.amber.core.service.PendingUserMessageMode
import app.amber.core.settings.Settings
import app.amber.feature.bot.SpecialistBot
import app.amber.feature.chat.impl.forChatBot
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.ui.components.ai.ChatInputSubmissionOwner
import app.amber.feature.ui.hooks.ChatInputState
import app.amber.review.ReflectionFixture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatPageInputActionsTest {
    @Test
    fun specialistStageSendsLocallyWithEitherRemoteHostSelectedForMain() {
        val bot = SpecialistBot(id = "specialist", name = "Specialist", conversationId = Uuid.random().toString())
        for (selectedRole in GatewayEndpointRole.entries) {
            assertEquals(null, stageDialogueRole(selectedRole, bot, bot.conversationId, "main"))
            assertEquals(selectedRole, stageDialogueRole(selectedRole, null, "main", "main"))
            assertEquals(null, stageDialogueRole(selectedRole, null, bot.conversationId, "main"))
        }
        assertEquals(null, stageDialogueRole(null, null, "main", "main"))
    }

    @Test
    fun archivedBotUsesItsEnabledVisionModelWithoutChangingGlobalChat() {
        val text = Model(modelId = "text", inputModalities = listOf(Modality.TEXT))
        val vision = Model(modelId = "vision", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
        val provider = ProviderSetting.Google(models = listOf(text, vision), enabled = true)
        val defaults = Settings(providers = listOf(provider), chatModelId = text.id)
        val bot = SpecialistBot(id = "bot", name = "助手", conversationId = "local", archived = true,
            modelId = vision.id.toString())
        assertEquals(vision.id, defaults.forChatBot(bot).chatModelId)
        assertEquals(text.id, defaults.chatModelId)
        assertEquals(text.id, defaults.copy(providers = listOf(provider.copy(enabled = false))).forChatBot(bot).chatModelId)
    }

    @Test
    fun sheetEditWithCloudOrMacSelectedStillValidatesLocalModelsVideoSupport() = runBlocking {
        val model = Model(modelId = "text-only", inputModalities = listOf(Modality.TEXT))
        val settings = Settings(providers = listOf(ProviderSetting.Google().addModel(model)), chatModelId = model.id)
        val catalog = ReflectionFixture.allocate<ProviderCatalog>()
        val input = ChatInputState().apply { bindToConversation("conversation-a") }
        val video = UIMessagePart.Video("data:video/mp4;base64,AQID", mime = "video/mp4")
        val draft = ChatMessageEditDraft(
            conversationId = "conversation-a",
            messageId = Uuid.random(),
            originalParts = listOf(UIMessagePart.Text("old caption"), video),
            initialText = "old caption",
        )
        var edits = 0
        val actions = ChatPageInputActions(
            input = input,
            submission = ChatInputSubmissionOwner(input),
            configurationIssue = null,
            generating = false,
            cloudDialogueMode = true,
            conversationId = "conversation-a",
            showError = { error("sheet errors stay inside sheet") },
            sendMessage = { _, _, _, _, _ -> error("new send") },
            editMessage = { _, _, _ -> edits++; true },
        )

        val result = actions.submitMessageEdit(
            draft = draft,
            editedText = "new caption",
            regenerate = true,
            validateLocalAttachments = { parts ->
                ImageAttachmentValidator.firstBlockingIssueForSend(
                    parts, settings, catalog, isCloudOrMacTarget = false,
                )?.message
            },
            resolveMessage = ::resolveRes,
        )

        assertEquals(
            ChatMessageEditSubmitResult.Rejected(ImageAttachmentStrings.english().mediaModelMissingVideo),
            result,
        )
        assertEquals(0, edits)
    }

    @Test
    fun savingAnEditNeedsNoModelButRegeneratingRejectsWithoutTouchingMainComposer() = runBlocking {
        val input = ChatInputState().apply {
            bindToConversation("conversation-a")
            setMessageText("unsent composer draft")
        }
        val messageId = Uuid.random()
        val draft = ChatMessageEditDraft(
            conversationId = "conversation-a",
            messageId = messageId,
            originalParts = listOf(UIMessagePart.Text("original")),
            initialText = "original",
        )
        val edits = mutableListOf<Triple<List<UIMessagePart>, Uuid, Boolean>>()
        val actions = actions(input) { parts, id, regenerate ->
            edits += Triple(parts, id, regenerate)
            true
        }

        val regenResult = actions.submitMessageEdit(
            draft = draft,
            editedText = "edited draft",
            regenerate = true,
            validateLocalAttachments = { error("must fail before media validation") },
            resolveMessage = ::resolveRes,
        )
        assertEquals(ChatMessageEditSubmitResult.Rejected("res:${R.string.chat_setup_missing_model}"), regenResult)
        assertTrue(edits.isEmpty())
        assertEquals("unsent composer draft", input.textContent.text.toString())

        val saveOnlyResult = actions.submitMessageEdit(
            draft = draft,
            editedText = "edited draft",
            regenerate = false,
            validateLocalAttachments = { error("save-only must work offline") },
            resolveMessage = ::resolveRes,
        )
        assertEquals(ChatMessageEditSubmitResult.Saved, saveOnlyResult)
        assertEquals(listOf(Triple(listOf(UIMessagePart.Text("edited draft")), messageId, false)), edits)
        assertEquals("unsent composer draft", input.textContent.text.toString())
    }

    @Test
    fun sheetEditIsSingleFlightAndPreservesDraftOnFailure() = runBlocking {
        val input = ChatInputState().apply { bindToConversation("conversation-a") }
        val video = UIMessagePart.Video("file:///missing.mp4")
        val target = Uuid.random()
        val draft = ChatMessageEditDraft(
            conversationId = "conversation-a",
            messageId = target,
            originalParts = listOf(UIMessagePart.Text("draft"), video),
            initialText = "draft",
        )
        var edits = 0
        val admitted = CompletableDeferred<Boolean>()
        val actions = ChatPageInputActions(
            input = input,
            submission = ChatInputSubmissionOwner(input),
            configurationIssue = null,
            generating = false,
            conversationId = "conversation-a",
            showError = { error("unexpected error") },
            sendMessage = { _, _, _, _, _ -> error("new send") },
            editMessage = { parts, id, _ ->
                assertEquals(listOf(UIMessagePart.Text("updated"), video), parts)
                assertEquals(target, id)
                edits++
                admitted.await()
            },
        )

        val blockedMedia = actions.submitMessageEdit(
            draft = draft,
            editedText = "updated",
            regenerate = true,
            validateLocalAttachments = { parts ->
                ImageAttachmentValidator.firstBlockingIssueForSend(
                    parts, Settings(), ReflectionFixture.allocate<ProviderCatalog>(), isCloudOrMacTarget = false,
                )?.message
            },
            resolveMessage = ::resolveRes,
        )
        assertTrue(blockedMedia is ChatMessageEditSubmitResult.Rejected)
        assertEquals(0, edits)

        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            actions.submitMessageEdit(
                draft = draft,
                editedText = "updated",
                regenerate = true,
                validateLocalAttachments = { null },
                resolveMessage = ::resolveRes,
            )
        }
        assertTrue(actions.isSubmittingMessageEdit)
        assertEquals(1, edits)
        assertEquals(
            ChatMessageEditSubmitResult.Busy,
            actions.submitMessageEdit(
                draft = draft,
                editedText = "updated",
                regenerate = false,
                validateLocalAttachments = { error("already saving") },
                resolveMessage = ::resolveRes,
            ),
        )
        admitted.complete(false)
        assertEquals(
            ChatMessageEditSubmitResult.Rejected("res:${R.string.chat_message_edit_failed}"),
            pending.await(),
        )
        assertFalse(actions.isSubmittingMessageEdit)
        assertEquals(1, edits)
    }

    @Test
    fun sheetEditBlocksWhileGeneratingAndAcrossConversationSwitch() = runBlocking {
        val input = ChatInputState().apply { bindToConversation("conversation-a") }
        val draft = ChatMessageEditDraft(
            conversationId = "conversation-a",
            messageId = Uuid.random(),
            originalParts = listOf(UIMessagePart.Text("hello")),
            initialText = "hello",
        )
        var edits = 0
        val actions = ChatPageInputActions(
            input = input,
            submission = ChatInputSubmissionOwner(input),
            configurationIssue = null,
            generating = true,
            conversationId = "conversation-a",
            showError = { error("unexpected error") },
            sendMessage = { _, _, _, _, _ -> error("new send") },
            editMessage = { _, _, _ -> edits++; true },
        )

        assertEquals(
            ChatMessageEditSubmitResult.Rejected("res:${R.string.chat_page_edit_generating}"),
            actions.submitMessageEdit(
                draft = draft,
                editedText = "edited",
                regenerate = true,
                validateLocalAttachments = { error("must block while generating") },
                resolveMessage = ::resolveRes,
            ),
        )
        assertEquals(0, edits)

        // Switching conversations during suspended validation must reject before persisting.
        val releaseValidation = CompletableDeferred<Unit>()
        actions.update(
            configurationIssue = null,
            generating = false,
            cloudDialogueMode = false,
            conversationId = "conversation-a",
            sendStage = null,
            isFollowupTargetActive = { false },
            nextSendRevision = { 1L },
            hideKeyboard = {},
            showError = { error("unexpected error") },
            sendMessage = { _, _, _, _, _ -> error("new send") },
            editMessage = { _, _, _ -> edits++; true },
        )
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            actions.submitMessageEdit(
                draft = draft,
                editedText = "edited",
                regenerate = true,
                validateLocalAttachments = {
                    releaseValidation.await()
                    null
                },
                resolveMessage = ::resolveRes,
            )
        }
        actions.update(
            configurationIssue = null,
            generating = false,
            cloudDialogueMode = false,
            conversationId = "conversation-b",
            sendStage = null,
            isFollowupTargetActive = { false },
            nextSendRevision = { 1L },
            hideKeyboard = {},
            showError = { error("unexpected error") },
            sendMessage = { _, _, _, _, _ -> error("new send") },
            editMessage = { _, _, _ -> edits++; true },
        )
        releaseValidation.complete(Unit)

        assertEquals(
            ChatMessageEditSubmitResult.Rejected("res:${R.string.error_title_operation}"),
            pending.await(),
        )
        assertEquals(0, edits)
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
            conversationId = "conversation-a",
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
        val draft = ChatMessageEditDraft(
            conversationId = "conversation-a",
            messageId = Uuid.random(),
            originalParts = parts,
            initialText = "/deepread https://example.org/article",
        )

        assertFalse(actions.send(PendingUserMessageMode.FOLLOWUP, parts))
        assertEquals(
            ChatMessageEditSubmitResult.Rejected("res:${R.string.chat_setup_missing_model}"),
            actions.submitMessageEdit(
                draft = draft,
                editedText = "/deepread https://example.org/article",
                regenerate = true,
                validateLocalAttachments = { null },
                resolveMessage = ::resolveRes,
            ),
        )
        assertEquals(0, sends)
        assertEquals(0, edits)
        assertEquals(listOf(R.string.chat_setup_missing_model), errors)
    }

    private fun resolveRes(resId: Int): String = "res:$resId"

    private fun actions(
        input: ChatInputState,
        edit: suspend (List<UIMessagePart>, Uuid, Boolean) -> Boolean,
    ) = ChatPageInputActions(
        conversationId = "conversation-a",
        input = input,
        submission = ChatInputSubmissionOwner(input),
        configurationIssue = ChatConfigurationIssue.MissingModel,
        generating = false,
        showError = { error("unexpected main-composer error") },
        sendMessage = { _, _, _, _, _ -> error("Edit confirmation must not submit a new message") },
        editMessage = edit,
    )
}
