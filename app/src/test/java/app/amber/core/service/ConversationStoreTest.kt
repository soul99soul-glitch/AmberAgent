package app.amber.core.service

import android.content.ContextWrapper
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.settings.secret.SecretCipher
import app.amber.core.settings.secret.SecretStore
import app.amber.core.settings.secret.SharedPrefsSecretStoreBackend
import app.amber.feature.macgateway.GatewayTokenVault
import app.amber.feature.macgateway.CloudProactiveRepository
import app.amber.feature.macgateway.ProactiveCard
import app.amber.feature.macgateway.ProactiveDeliveryReceipts
import app.amber.feature.macgateway.ProactiveEventMeta
import app.amber.feature.macgateway.MacGatewayConnection
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.SseFrameParser
import app.amber.feature.macgateway.SseRawFrame
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import app.amber.agent.PersonalAgentMainSessionStore
import app.amber.feature.bot.SpecialistBotStore
import app.amber.feature.macgateway.ChatSyncConversations
import app.amber.feature.macgateway.ChatSyncBatch
import app.amber.feature.macgateway.ChatSyncMessage
import app.amber.feature.macgateway.remoteNode
import app.amber.ai.ui.ToolApprovalState
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.coroutines.withTimeoutOrNull
import app.amber.feature.macgateway.MacGatewayClient
import app.amber.feature.macgateway.MemorySyncTarget
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessagePart
import app.amber.agent.data.db.fts.MessageFtsManager
import app.amber.core.files.FileFolders
import app.amber.core.files.FilesManager
import app.amber.core.infra.AppScope
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.repository.ConversationRepository
import app.amber.core.repository.FilesRepository
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.core.sync.core.SyncRestoreWriteEpoch
import app.amber.core.sync.core.SyncRestoreWriteGate
import app.amber.core.sync.core.SyncRestoreWriteRejectedException
import app.amber.feature.cron.projectLocalProactiveResultToConversation
import app.amber.feature.cron.AgentCronTask
import app.amber.feature.cron.CronReport
import app.amber.feature.cron.CronUiRun
import app.amber.feature.cron.deliveredFirstEdit
import app.amber.core.ai.generative.GenUiStreamReducer
import app.amber.feature.voice.VoiceCallRuntimeRegistry
import app.amber.feature.voice.VoiceChatDelivery
import app.amber.feature.voice.finishVoiceDelivery
import app.amber.feature.voice.voiceChatReceipt
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.ConversationStoreCloudDialogueSink
import app.amber.feature.macgateway.CrossDeviceInboxCardProjector
import app.amber.feature.macgateway.RelayContract
import app.amber.feature.macgateway.RelayFilePersistResult
import app.amber.feature.macgateway.RelayItemMeta
import app.amber.feature.runtime.DurableRuntimeTestBase
import app.amber.review.ReflectionFixture
import kotlin.uuid.Uuid
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationStoreTest : DurableRuntimeTestBase() {
    @Test
    fun firstCronTemplateRequiresTheSameDeliveredSnapshot() = runBlocking {
        val fixture = fixture()
        val source = Uuid.random()
        val target = Uuid.random().toString()
        val task = AgentCronTask("task", "简报", "查天气", "0 9 * * *", "UTC", source.toString(), true, 1, 2, nextRunAtMs = 3)
        val run = CronUiRun(task, "occurrence")
        val snapshot = GenUiStreamReducer.fromRenderNativeToolInput(
            """{"nodes":[{"id":"root","type":"Text","bind":"/data/plan"}],"data":{"plan":"晴"},"fallback":"**天气晴**"}""",
            "native_report", "execution",
        ).snapshot!!
        val report = CronReport(snapshot.fallback, "天气晴", snapshot)
        suspend fun deliver(id: String?, body: String? = report.body) = projectLocalProactiveResultToConversation(
            fixture.store, id, source, run.projectionKey, task.title, body, run, snapshot,
        )
        for (id in listOf(null, "missing", source.toString())) {
            val rejected = deliver(id)
            assertEquals(DialogueNodeAppendResult.Rejected, rejected)
            assertNull(run.deliveredFirstEdit(rejected, id, report, fixture.repo))
        }
        assertNull(run.deliveredFirstEdit(DialogueNodeAppendResult.AlreadyPresent, target, report, fixture.repo))
        assertNull(run.deliveredFirstEdit(deliver(target, "[WATCH_SILENT]"), target, report, fixture.repo))
        val inserted = deliver(target)
        assertEquals(DialogueNodeAppendResult.Inserted, inserted)
        assertTrue(run.deliveredFirstEdit(inserted, target, report, fixture.repo) != null)
        val replay = deliver(target)
        assertEquals(DialogueNodeAppendResult.AlreadyPresent, replay)
        assertTrue(run.deliveredFirstEdit(replay, target, report, fixture.repo) != null)
        assertNull(run.deliveredFirstEdit(replay, target, report.copy(body = "不同内容"), fixture.repo))
        fixture.store.markDeleted(Uuid.parse(target), fixture.gate.currentEpoch())
        assertNull(run.deliveredFirstEdit(deliver(target), target, report, fixture.repo))
    }

    @get:Rule val queueDirectory = TemporaryFolder()
    private val fixtures = mutableListOf<Fixture>()

    @After
    fun closeStores() {
        fixtures.forEach { it.close() }
    }

    @Test
    fun separateVoiceEchoDoesNotReturnAfterReopeningThePersistedTail() = runBlocking {
        val fixture = fixture()
        val body = UIMessage.assistant("资料")
        val receipt = UIMessagePart.Tool("call", "send_to_chat", """{"content":"资料"}""",
            output = listOf(UIMessagePart.Text(voiceChatReceipt("sent", body.id).toString())))
        val step = UIMessage.assistant("").copy(parts = listOf(receipt))
        val echo = UIMessage.assistant("资料")
        val original = conversation(100).let {
            it.copy(messageNodes = it.messageNodes + listOf(body, step, echo).map { msg -> MessageNode.of(msg) })
        }
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        fixture.store.updateConversationState(original.id) {
            it.copy(messageNodes = it.messageNodes.finishVoiceDelivery(setOf(step.id, echo.id)))
        }
        val window = fixture.store.getConversationFlow(original.id).value
        assertEquals(step.id, window.currentMessages.last().id)
        fixture.store.updateConversationState(original.id) { it.copy(title = "语音整理") }
        assertTrue(fixture.store.checkpointConversation(original.id, window, force = true))
        val reloaded = fixture.repo.getConversationById(original.id)!!.currentMessages
        assertEquals(original.currentMessages.dropLast(1).map { it.id }, reloaded.map { it.id })
        assertEquals(original.currentMessages.dropLast(1), reloaded)
        assertNull(MessageFtsManager(database).findNodeIdForMessage(original.id.toString(), echo.id.toString()))
    }

    @Test
    fun voiceSendExpiringDuringPersistenceRollsBackBeforePublication() = runBlocking {
        val fixture = fixture()
        val original = conversation(1).copy(messageNodes = listOf(MessageNode.of(UIMessage.assistant("确认"))))
        val id = original.id
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(id)
        val flow = fixture.store.getConversationFlow(id)
        for (before in listOf(emptySet(), setOf(original.currentMessages.last().id))) {
            val delivery = VoiceChatDelivery(id) { node, _, current ->
                fixture.store.appendDialogueNode(id, node, beforeAssistantIds = before) {
                    // Simulate a redial after admission, before the Room transaction commits.
                    val valid = current()
                    if (valid) VoiceCallRuntimeRegistry.deactivate(id.toString())
                    valid
                } == DialogueNodeAppendResult.Inserted
            }
            VoiceCallRuntimeRegistry.activate(id.toString())
            VoiceCallRuntimeRegistry.bind(delivery)
            val receipt = delivery.send(Json.parseToJsonElement("""{"content":"旧资料"}""").jsonObject)
            assertEquals("false", receipt["visible"]!!.jsonPrimitive.content)
            assertEquals(original.currentMessages, flow.value.currentMessages)
            assertEquals(original.currentMessages, fixture.repo.getConversationById(id)!!.currentMessages)
        }
    }

    @Test
    fun voiceSendPublishesOnlyAfterRoomCommitAndKeepsAssistantConfirmationLast() = runBlocking {
        val fixture = fixture()
        val assistant = UIMessage.assistant("已发送")
        val original = conversation(1).let { it.copy(messageNodes = it.messageNodes + MessageNode.of(assistant)) }
        val id = original.id
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(id)
        val flow = fixture.store.getConversationFlow(id)
        val delivery = VoiceChatDelivery(id) { node, ownedIds, current ->
            fixture.store.appendDialogueNode(id, node, beforeAssistantIds = ownedIds, isCurrent = current) ==
                DialogueNodeAppendResult.Inserted
        }
        VoiceCallRuntimeRegistry.activate(id.toString())
        VoiceCallRuntimeRegistry.bind(delivery)
        try {
            val args = Json.parseToJsonElement("""{"title":" 标题 ","content":" 正文 "}""").jsonObject
            val result = delivery.send(args, setOf(assistant.id))
            assertEquals("true", result["visible"]!!.jsonPrimitive.content)
            val saved = fixture.repo.getConversationById(id)!!.currentMessages
            assertEquals(saved, flow.value.currentMessages)
            assertEquals(assistant.id, saved.last().id)
            assertEquals(result["message_id"]!!.jsonPrimitive.content, saved[1].id.toString())
            assertEquals("**标题**\n\n正文", saved[1].toText())
            database.openHelper.writableDatabase.execSQL(
                """CREATE TRIGGER reject_voice BEFORE UPDATE ON conversationentity
                   BEGIN SELECT RAISE(ABORT, 'write failed'); END""",
            )
            assertEquals("false", delivery.send(args)["visible"]!!.jsonPrimitive.content)
            assertEquals(saved, flow.value.currentMessages)
            assertEquals(saved, fixture.repo.getConversationById(id)!!.currentMessages)
        } finally {
            VoiceCallRuntimeRegistry.deactivate(id.toString())
        }
    }

    @Test
    fun crossDeviceFileIsOnlyDownloadedInItsOwningConversation() = runBlocking {
        val fixture = fixture()
        val original = conversation(1)
        val other = conversation(1)
        fixture.repo.insertConversation(original)
        fixture.repo.insertConversation(other)
        val meta = RelayItemMeta(id = "photo", kind = RelayContract.KIND_IMAGE, filename = "image-1.jpg")
        val card = CrossDeviceInboxCardProjector.incomingRelayFileCard(meta)
        assertTrue(fixture.store.upsertCrossDeviceCard(original.id, card))
        var downloads = 0
        CrossDeviceInboxCardProjector.materializeIntoConversation(
            fixture.store, other.id, approvals = emptyList(), relayItems = listOf(meta),
            persistImageRelay = { downloads++; RelayFilePersistResult.TransientFailure },
        )
        assertEquals(0, downloads)
        assertNull(fixture.store.findCrossDeviceCard(other.id, card.cardId))
    }

    @Test
    fun crossDeviceFileLateReplayCannotEraseDownloadedPathInMemoryOrRoom() = runBlocking {
        val fixture = fixture()
        val original = conversation(1)
        fixture.repo.insertConversation(original)
        val card = CrossDeviceInboxCardProjector.incomingRelayFileCard(
            RelayItemMeta(id = "file", kind = RelayContract.KIND_FILE, filename = "report.pdf"),
        )
        val file = queueDirectory.newFile("report.pdf")
        val ready = CrossDeviceInboxCardProjector.withLocalFile(card, Uri.fromFile(file).toString())
        assertTrue(fixture.store.upsertCrossDeviceCard(original.id, card))
        assertTrue(fixture.store.upsertCrossDeviceCard(original.id, ready))
        fixture.store.upsertCrossDeviceCard(original.id, card)
        assertEquals(ready, fixture.store.findCrossDeviceCard(original.id, card.cardId))
        assertEquals(ready, fixture.repo.getConversationById(original.id)!!.currentMessages.last().parts.single())
    }

    @Test
    fun crossDeviceFileOutsideLoadedTailCanBeResolvedAndReopened() = runBlocking {
        val first = fixture()
        val card = CrossDeviceInboxCardProjector.incomingRelayFileCard(
            RelayItemMeta(id = "historical", kind = RelayContract.KIND_IMAGE, filename = "image-1.jpg"),
        )
        val id = first.store.crossDeviceCardNodeId(card.cardId)
        val message = UIMessage(id = id, role = app.amber.ai.core.MessageRole.ASSISTANT, parts = listOf(card))
        val original = conversation(90).let {
            it.copy(messageNodes = listOf(MessageNode(id = id, messages = listOf(message), selectIndex = 0)) + it.messageNodes)
        }
        first.repo.insertConversation(original)
        first.store.ensureInitialized(original.id)
        assertFalse(first.store.getConversationFlow(original.id).value.messageNodes.any { it.id == id })
        val ready = CrossDeviceInboxCardProjector.withLocalFile(card, "file:///chat_images/old/image-1.jpg")
        assertTrue(first.store.upsertCrossDeviceCard(original.id, ready))
        assertFalse(first.store.upsertCrossDeviceCard(original.id, card))
        assertEquals(ready, fixture().store.findCrossDeviceCard(original.id, card.cardId))
    }

    @Test
    fun crossDeviceCardReplayKeepsOriginalConversationAndTerminalStatus() = runBlocking {
        val first = fixture()
        val original = conversation(1)
        val other = conversation(1)
        first.repo.insertConversation(original)
        first.repo.insertConversation(other)
        val pending = UIMessagePart.CrossDeviceCard(
            kind = "approval",
            cardId = "approval:CLOUD:request-1",
            sourceDeviceId = "mac",
            sourceDeviceName = "Mac",
            title = "等待批准",
            status = "pending",
            createdAt = 3_000L,
            payload = kotlinx.serialization.json.JsonObject(emptyMap()),
        )
        assertTrue(first.store.upsertCrossDeviceCard(original.id, pending))
        val completed = pending.copy(status = "done")
        assertTrue(first.store.upsertCrossDeviceCard(original.id, completed))

        val reopened = fixture()
        assertFalse(reopened.store.upsertCrossDeviceCard(original.id, pending))
        assertFalse(reopened.store.upsertCrossDeviceCard(other.id, pending))
        val persisted = reopened.repo.getConversationById(original.id)!!.currentMessages.flatMap { it.parts }
        assertEquals(listOf(completed), persisted.filterIsInstance<UIMessagePart.CrossDeviceCard>())
        assertEquals(other.messageNodes, reopened.repo.getConversationById(other.id)!!.messageNodes)
    }

    @Test
    fun cloudHandoffPersistsChangesAfterCheckpointWithoutRunningSuccessActions() = runBlocking {
        val f = fixture()
        val original = conversation(2)
        f.repo.insertConversation(original)
        f.store.ensureInitialized(original.id)
        val checkpoint = f.store.getConversationFlow(original.id).value
        val load = f.store.getTimelineLoadStateFlow(original.id).value
        assertTrue(f.store.checkpointConversation(original.id, checkpoint, force = true))
        val final = checkpoint.copy(messageNodes = checkpoint.messageNodes + MessageNode.of(UIMessage.user("补充")))
        f.store.updateConversation(original.id, final)
        assertNull(f.store.persistLocalGeneration(true, true, checkpoint, load))
        assertEquals(final.messageNodes, f.repo.getConversationById(original.id)!!.messageNodes)
    }

    @Test
    fun `tail checkpoint preserves unloaded history and latest window edits`() = runBlocking {
        val fixture = fixture()
        val original = conversation(125)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val flow = fixture.store.getConversationFlow(original.id)
        assertEquals(80, flow.value.messageNodes.size)
        assertEquals(45, fixture.store.getTimelineLoadStateFlow(original.id).value.oldestLoadedIndex)
        val edited = flow.value.messageNodes.first().copy(messages = listOf(UIMessage.user("edited tail")))
        val appended = MessageNode.of(UIMessage.user("new input"))
        val changed = flow.value.copy(
            messageNodes = listOf(edited) + flow.value.messageNodes.drop(1) + appended,
        )
        fixture.store.updateConversation(original.id, changed)
        assertTrue(fixture.store.checkpointConversation(original.id, changed, force = true))
        val persisted = fixture.repo.getConversationById(original.id)!!
        assertEquals(original.messageNodes.take(45), persisted.messageNodes.take(45))
        assertEquals(126, persisted.messageNodes.size)
        assertEquals(edited, persisted.messageNodes[45])
        assertEquals(appended, persisted.messageNodes.last())
        assertEquals(81, flow.value.messageNodes.size)
    }

    @Test
    fun `append returns only after its window is durable without expanding the UI history`() = runBlocking {
        val fixture = fixture()
        val original = conversation(125)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val appended = MessageNode.of(UIMessage.user("New input"))
        fixture.store.appendUserNode(original.id, appended)
        assertEquals(original.messageNodes + appended, fixture.repo.getConversationById(original.id)!!.messageNodes)
        assertEquals(81, fixture.store.getConversationFlow(original.id).value.messageNodes.size)
        assertEquals(45, fixture.store.getTimelineLoadStateFlow(original.id).value.oldestLoadedIndex)
    }

    @Test
    fun `local reaction rejects assistant targets and replay keeps the saved reaction`() = runBlocking {
        val fixture = fixture()
        val user = UIMessage.user("你好")
        val assistant = UIMessage.assistant("早")
        val chat = conversation(0).copy(messageNodes = listOf(MessageNode.of(user), MessageNode.of(assistant)))
        fixture.repo.insertConversation(chat)
        assertFalse(fixture.store.applyLocalAgentReaction(chat.id, assistant.id.toString(), "👍").applied)
        assertTrue(fixture.store.applyLocalAgentReaction(chat.id, emoji = "👍", updatedAtMs = 1).changed)
        val replay = fixture.store.applyLocalAgentReaction(chat.id, user.id.toString(), "👍", updatedAtMs = 2)
        assertTrue(replay.applied)
        assertFalse(replay.changed)
        val saved = fixture.repo.getConversationById(chat.id)!!.currentMessages
        assertEquals(1L, saved.first().reactions.values.single().updatedAtMs)
        assertTrue(saved.last().reactions.isEmpty())
    }

    @Test
    fun `generation reads full history with fresh window without publishing it to UI`() = runBlocking {
        val fixture = fixture()
        val original = conversation(125)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val flow = fixture.store.getConversationFlow(original.id)
        val appended = MessageNode.of(UIMessage.user("not checkpointed yet"))
        fixture.store.updateConversation(original.id, flow.value.copy(messageNodes = flow.value.messageNodes + appended))
        val generatedFrom = fixture.store.loadFullConversationForGeneration(original.id)
        assertEquals(original.messageNodes + appended, generatedFrom.messageNodes)
        assertEquals(81, flow.value.messageNodes.size)
        assertEquals(45, fixture.store.getTimelineLoadStateFlow(original.id).value.oldestLoadedIndex)
        assertEquals(original, fixture.repo.getConversationById(original.id))
    }

    @Test
    fun `failed full save from a tail never publishes expanded history or proposed metadata`() = runBlocking {
        val fixture = fixture()
        val original = conversation(125)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val flow = fixture.store.getConversationFlow(original.id)
        val tail = flow.value
        database.openHelper.writableDatabase.execSQL(
            """CREATE TRIGGER reject_save BEFORE UPDATE ON conversationentity
                BEGIN SELECT RAISE(ABORT, 'write failed'); END""",
        )
        assertTrue(runCatching { fixture.store.saveConversation(original.id, tail.copy(title = "failed")) }.isFailure)
        assertEquals(tail, flow.value)
        assertFalse(fixture.store.getTimelineLoadStateFlow(original.id).value.isFullyLoaded)
        assertEquals(original, fixture.repo.getConversationById(original.id))
    }

    @Test
    fun `full save from tail retains unloaded nodes while applying latest metadata`() = runBlocking {
        val fixture = fixture()
        val original = conversation(125)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val changed = fixture.store.getConversationFlow(original.id).value.copy(title = "New title", isPinned = true)
        fixture.store.saveConversation(original.id, changed)
        val persisted = fixture.repo.getConversationById(original.id)!!
        assertEquals(original.messageNodes, persisted.messageNodes)
        assertEquals("New title", persisted.title)
        assertTrue(persisted.isPinned)
        assertTrue(fixture.store.getTimelineLoadStateFlow(original.id).value.isFullyLoaded)
    }

    @Test
    fun `concurrent initialization cannot overwrite the first accepted message`() = runBlocking {
        val settings = MutableStateFlow(Settings.dummy())
        val fixture = fixture(settings = settings)
        val id = Uuid.random()
        val firstMessage = MessageNode.of(UIMessage.user("first"))
        val firstInit = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.store.ensureInitialized(id)
            fixture.store.updateConversation(id, fixture.store.getConversationFlow(id).value.copy(messageNodes = listOf(firstMessage)))
        }
        val secondInit = async(start = CoroutineStart.UNDISPATCHED) { fixture.store.ensureInitialized(id) }
        settings.value = Settings()
        firstInit.await()
        secondInit.await()
        fixture.store.ensureInitialized(id)
        assertEquals(listOf(firstMessage), fixture.store.getConversationFlow(id).value.messageNodes)
    }

    @Test
    fun `tombstone prevents checkpoint and full save from resurrecting deleted history until undo`() = runBlocking {
        val fixture = fixture()
        val original = conversation(2)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        fixture.store.markDeleted(original.id, fixture.gate.currentEpoch())
        fixture.store.deletePersisted(original, deferCleanup = true, expectedRestoreEpoch = fixture.gate.currentEpoch())
        fixture.store.checkpointConversation(original.id, original, force = true)
        assertFalse(fixture.store.saveConversation(original.id, original.copy(title = "stale writer")))
        assertNull(fixture.repo.getConversationById(original.id))
        fixture.store.markConversationRestored(original.id)
        fixture.store.saveConversation(original.id, original)
        assertEquals(original, fixture.repo.getConversationById(original.id))
    }

    @Test
    fun `local cloud echo requires a committed node and late remote echo is ignored on a tombstone`() = runBlocking {
        val original = conversation(0)
        val fixture = fixture()
        val sink = ConversationStoreCloudDialogueSink(fixture.store)
        val id = original.id.toString()
        val acceptedId = Uuid.random()
        sink.appendLocalUserMessage(id, "accepted", null, acceptedId.toString())
        val saved = fixture.repo.getConversationById(original.id)!!
        assertEquals(acceptedId, saved.currentMessages.single().id)
        assertEquals("accepted", saved.title)
        val flow = fixture.store.getConversationFlow(original.id)
        val before = flow.value
        val epoch = fixture.gate.currentEpoch()
        fixture.store.markDeleted(original.id, epoch)
        fixture.store.deletePersisted(saved, deferCleanup = false, expectedRestoreEpoch = epoch)

        val rejected = runCatching { sink.appendLocalUserMessage(id, "new", null, Uuid.random().toString()) }
        assertTrue(rejected.exceptionOrNull() is IllegalStateException)
        sink.appendUserMessage(id, "late remote echo", "old-event")
        assertSame(before, flow.value)
        assertNull(fixture.repo.getConversationById(original.id))
    }

    @Test
    fun `proactive delivery distinguishes a newly persisted reply from replay and a deleted target`() = runBlocking {
        val fixture = fixture()
        val source = Uuid.random()
        val target = Uuid.random()
        suspend fun project() = projectLocalProactiveResultToConversation(
            conversationStore = fixture.store,
            targetConversationId = target.toString(),
            sourceConversationId = source,
            projectionKey = "cron:task:occurrence",
            taskTitle = "Report",
            replyText = "Ready",
        )
        assertEquals(DialogueNodeAppendResult.Inserted, project())
        assertEquals(DialogueNodeAppendResult.AlreadyPresent, project())
        assertEquals(1, fixture.repo.getConversationById(target)!!.messageNodes.size)
        fixture.store.markDeleted(target, fixture.gate.currentEpoch())
        assertEquals(DialogueNodeAppendResult.Rejected, project())
    }

    @Test
    fun `gateway namespaces isolate matching UUIDs and ACKs bind offscreen Room messages without restoring deleted previews`() = runBlocking {
        val fixture = fixture()
        val initial = conversation(100)
        val conv = initial.id.toString()
        val target = MessageOriginRef(conv, "cloud-main", "source")
        val quote = MessageReplyTo(conv, "cloud-main", target.eventId, preview = "private preview", targetGatewayId = "a")
        val pending = UIMessage.user("queued").copy(replyTo = quote.asUnavailable(), originGatewayId = "a")
        val other = UIMessage.user("references the same ID").copy(replyTo = MessageReplyTo(conv, "local", pending.id.toString()))
        val seeded = initial.copy(messageNodes = listOf(MessageNode.of(other), MessageNode.of(pending)) + initial.messageNodes)
        fixture.repo.insertConversation(seeded)
        fixture.store.ensureInitialized(seeded.id)
        val cloud = ConversationStoreCloudDialogueSink(fixture.store).scopedToGateway("a")
        val cloudB = ConversationStoreCloudDialogueSink(fixture.store).scopedToGateway("b")
        val mac = ConversationStoreCloudDialogueSink(fixture.store, GatewayEndpointRole.MAC).scopedToGateway("mac")
        assertFalse(fixture.store.getConversationFlow(seeded.id).value.currentMessages.any { it.id == pending.id })
        val event = Uuid.random().toString()
        val cloudOrigin = MessageOriginRef(conv, "cloud-main", event)
        val macOrigin = MessageOriginRef(conv, "mac-main", event)
        assertTrue(fixture.store.readOlderTimelinePageForPrewarm(seeded.id).any { it.currentMessage.id == pending.id })
        assertTrue(cloud.bindMessageOrigin(conv, pending.id.toString(), MessageOriginRef(conv, "cloud-main", "receipt"), quote))
        fixture.store.loadOlderTimelinePage(seeded.id)
        val loadedReceipt = fixture.store.getConversationFlow(seeded.id).value.currentMessages.first { it.id == pending.id }
        assertEquals("receipt", loadedReceipt.originRef?.eventId)
        cloud.appendAssistantReplyWithMeta(conv, "one", event, "topic", cloudOrigin)
        mac.appendAssistantReplyWithMeta(conv, "two", event, "topic", macOrigin)
        cloudB.appendAssistantReplyWithMeta(conv, "three", event, "topic", cloudOrigin)
        cloud.applyMessageReaction(cloudOrigin, "user", "👍", 1, 42, "cloud-main")
        val durable = fixture.repo.getConversationById(initial.id)!!.currentMessages
        assertEquals(other, durable.first { it.id == other.id })
        val acknowledged = durable.first { it.id == pending.id }
        assertEquals("receipt", acknowledged.originRef?.eventId)
        assertEquals(quote.asUnavailable(), acknowledged.replyTo)
        val arrivals = durable.takeLast(3)
        assertEquals(listOf("a", "mac", "b"), arrivals.map { it.originGatewayId })
        assertEquals(3, arrivals.map { it.id }.distinct().size)
        assertEquals(listOf("👍", null, null), arrivals.map { it.reactions["user"]?.emoji })
    }

    @Test
    fun `deleted main session reopens empty and saves new input without resurrecting old files or index`() = runBlocking {
        val seeded = conversation(90)
        val fixture = fixture(isMainConversation = { it == seeded.id })
        val attachment = context.filesDir.resolve(FileFolders.UPLOAD).resolve("${seeded.id}.txt")
        attachment.parentFile!!.mkdirs()
        attachment.writeText("old attachment")
        val old = UIMessage.user("old text").let { message ->
            message.copy(parts = message.parts + UIMessagePart.Document(Uri.fromFile(attachment).toString(), attachment.name))
        }
        val original = seeded.copy(messageNodes = listOf(MessageNode.of(old)) + seeded.messageNodes)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val displayed = fixture.store.getConversationFlow(original.id)
        val tail = displayed.value
        assertTrue(tail.messageNodes.size < original.messageNodes.size)
        val fts = MessageFtsManager(database)
        assertNotNull(fts.findNodeIdForMessage(original.id.toString(), old.id.toString()))

        val epoch = fixture.gate.currentEpoch()
        fixture.store.markDeleted(original.id, epoch)
        fixture.store.deletePersisted(tail, deferCleanup = false, expectedRestoreEpoch = epoch)
        fixture.store.ensureInitialized(original.id)
        assertTrue(displayed.value.messageNodes.isEmpty())
        assertFalse(attachment.exists())
        assertNull(fts.findNodeIdForMessage(original.id.toString(), old.id.toString()))
        assertNull(fixture.repo.getConversationById(original.id))

        val first = MessageNode.of(UIMessage.user("first after delete"))
        fixture.store.appendUserNode(original.id, first)
        fixture.store.updateConversation(original.id, tail)
        fixture.store.checkpointConversation(original.id, tail, force = true)
        fixture.store.saveConversation(original.id, original)
        assertEquals(listOf(first), displayed.value.messageNodes)
        assertEquals(listOf(first), fixture.repo.getConversationById(original.id)!!.messageNodes)
    }

    @Test
    fun `new main input waits for deferred attachment cleanup before becoming durable`() = runBlocking {
        val original = conversation(2)
        val fixture = fixture(isMainConversation = { it == original.id })
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val epoch = fixture.gate.currentEpoch()
        fixture.store.markDeleted(original.id, epoch)
        fixture.store.deletePersisted(original, deferCleanup = true, expectedRestoreEpoch = epoch)
        val first = MessageNode.of(UIMessage.user("sent while leaving History"))
        val write = async(start = CoroutineStart.UNDISPATCHED) { fixture.store.appendUserNode(original.id, first) }
        assertFalse(write.isCompleted)
        fixture.store.purgeDeletedConversation(original)
        write.await()
        assertEquals(listOf(first), fixture.repo.getConversationById(original.id)!!.messageNodes)
    }

    @Test
    fun `undo of a deleted main conversation reloads its original timeline`() = runBlocking {
        val original = conversation(2)
        val fixture = fixture(isMainConversation = { it == original.id })
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val epoch = fixture.gate.currentEpoch()
        fixture.store.markDeleted(original.id, epoch)
        fixture.store.deletePersisted(original, deferCleanup = true, expectedRestoreEpoch = epoch)
        fixture.store.ensureInitialized(original.id)
        fixture.repo.insertConversation(original)
        fixture.store.markConversationRestored(original.id)
        fixture.store.ensureInitialized(original.id)
        assertEquals(original.messageNodes, fixture.store.getConversationFlow(original.id).value.messageNodes)
    }

    @Test
    fun `committed restore invalidates the same subscriptions and rejects old writers`() = runBlocking {
        val fixture = fixture()
        val original = conversation(2)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val flow = fixture.store.getConversationFlow(original.id)
        val timeline = fixture.store.getTimelineLoadStateFlow(original.id)
        val session = fixture.store.session(original.id)
        fixture.queue.enqueuePendingUserMessage(original.id, PendingUserMessage("old pending", UIMessage.user("old").parts))
        val oldEpoch = fixture.gate.currentEpoch()
        fixture.gate.withRestore {
            fixture.repo.updateConversation(original.copy(title = "Restored"))
            fixture.gate.markDataCommitted()
        }
        assertSame(flow, fixture.store.getConversationFlow(original.id))
        assertSame(timeline, fixture.store.getTimelineLoadStateFlow(original.id))
        assertFalse(timeline.value.initialized)
        assertTrue(flow.value.messageNodes.isEmpty())
        assertTrue(session.pendingUserMessages.value.isEmpty())
        val failure = runCatching {
            withContext(SyncRestoreWriteEpoch(oldEpoch)) { fixture.store.saveConversation(original.id, original) }
        }.exceptionOrNull()
        assertTrue(failure is SyncRestoreWriteRejectedException)
        fixture.store.ensureInitialized(original.id)
        assertEquals("Restored", flow.value.title)
    }

    @Test
    fun `failed restore without data commit keeps loaded state and tombstone`() = runBlocking {
        val fixture = fixture()
        val original = conversation(2)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val flow = fixture.store.getConversationFlow(original.id)
        fixture.store.markDeleted(original.id, fixture.gate.currentEpoch())
        runCatching { fixture.gate.withRestore { error("restore failed before commit") } }
        assertEquals(original, flow.value)
        fixture.store.saveConversation(original.id, original.copy(title = "stale"))
        assertEquals(original, fixture.repo.getConversationById(original.id))
    }

    @Test
    fun `idle timeout retains pending input and evicts only an unused empty session`() = runTest {
        val fixture = fixture(scope = backgroundScope)
        val queuedId = Uuid.random()
        val idleId = Uuid.random()
        val queued = fixture.store.session(queuedId)
        fixture.queue.enqueuePendingUserMessage(queuedId, PendingUserMessage("queued", UIMessage.user("keep").parts))
        fixture.store.addConversationReference(queuedId)
        fixture.store.removeConversationReference(queuedId)
        fixture.store.addConversationReference(idleId)
        fixture.store.removeConversationReference(idleId)
        advanceTimeBy(5_001)
        runCurrent()
        assertSame(queued, fixture.store.sessionOrNull(queuedId))
        assertNotNull(fixture.store.getConversationFlowOrNull(queuedId))
        assertNull(fixture.store.getConversationFlowOrNull(idleId))
    }

    @Test
    fun `incremental dirty node persistence updates edited and appended nodes and indexes deferred FTS`() = runBlocking {
        val fixture = fixture()
        val original = conversation(100)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val flow = fixture.store.getConversationFlow(original.id)
        val fts = MessageFtsManager(database)

        // 1. Append a new user node -> uses incremental dirty-node path and indexes FTS.
        val userNode = MessageNode.of(UIMessage.user("IncrementalAlpha"))
        fixture.store.appendUserNode(original.id, userNode)
        assertEquals(1, fixture.store.incrementalPersistCount.get())
        assertEquals(userNode.id.toString(), fts.findNodeIdForMessage(original.id.toString(), userNode.currentMessage.id.toString()))

        // 2. Streaming checkpoint with indexFts=false persists node without FTS yet, then final indexFts=true indexes it.
        val assistantMsg = UIMessage.assistant("StreamedBetaToken")
        val assistantNode = MessageNode.of(assistantMsg)
        val withAssistant = flow.value.copy(messageNodes = flow.value.messageNodes + assistantNode)
        fixture.store.updateConversation(original.id, withAssistant)
        fixture.store.persistConversationWindow(original.id, withAssistant, indexFts = false)
        assertEquals(2, fixture.store.incrementalPersistCount.get())
        assertNull(fts.findNodeIdForMessage(original.id.toString(), assistantMsg.id.toString()))

        // Finalize with identical node content: deferred FTS tracking must still index assistantNode.
        fixture.store.persistConversationWindow(original.id, withAssistant, indexFts = true)
        assertEquals(3, fixture.store.incrementalPersistCount.get())
        assertEquals(assistantNode.id.toString(), fts.findNodeIdForMessage(original.id.toString(), assistantMsg.id.toString()))

        val persisted = fixture.repo.getConversationById(original.id)!!
        assertEquals(102, persisted.messageNodes.size)
        assertEquals(original.messageNodes.take(20), persisted.messageNodes.take(20))
        assertEquals(userNode, persisted.messageNodes[100])
        assertEquals(assistantNode, persisted.messageNodes[101])
    }

    @Test
    fun `delayed voice checkpoint keeps both the final transcript and following task reply`() = runBlocking {
        val fixture = fixture()
        val original = conversation(100)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        val user = MessageNode.of(UIMessage.user("明天"))
        val taskReply = MessageNode.of(UIMessage.assistant("上午十点开会"))
        fixture.store.updateConversationState(original.id) { it.copy(messageNodes = it.messageNodes + user) }
        val pendingSave = async(start = CoroutineStart.LAZY) { fixture.store.persistCurrentWindow(original.id) }
        val finalUser = user.copy(messages = listOf(user.currentMessage.copy(parts = listOf(UIMessagePart.Text("明天几点开会")))))
        fixture.store.updateConversationState(original.id) {
            it.copy(messageNodes = it.messageNodes.dropLast(1) + finalUser + taskReply)
        }
        assertTrue(pendingSave.await())
        assertEquals(original.messageNodes + finalUser + taskReply, fixture.repo.getConversationById(original.id)!!.messageNodes)
        assertEquals(listOf(finalUser, taskReply), fixture.store.getConversationFlow(original.id).value.messageNodes.takeLast(2))
    }

    @Test
    fun `reopened session indexes checkpointed messages on the next indexed write`() = runBlocking {
        val initial = fixture()
        val original = conversation(2)
        initial.repo.insertConversation(original)
        initial.store.ensureInitialized(original.id)
        val assistant = UIMessage.assistant("Checkpoint before restart")
        val node = MessageNode.of(assistant)
        val checkpoint = original.copy(messageNodes = original.messageNodes + node)
        initial.store.persistConversationWindow(original.id, checkpoint, indexFts = false)

        val fts = MessageFtsManager(database)
        val id = original.id.toString()
        assertNull(fts.findNodeIdForMessage(id, assistant.id.toString()))

        val reopened = fixture().store
        reopened.ensureInitialized(original.id)
        reopened.appendUserNode(original.id, MessageNode.of(UIMessage.user("Continue after restart")))

        assertEquals(node.id.toString(), fts.findNodeIdForMessage(id, assistant.id.toString()))
    }

    @Test
    fun `prewarmed older timeline page hands off once to loadOlderTimelinePage and clears cache`() = runBlocking {
        val fixture = fixture()
        val original = conversation(160)
        fixture.repo.insertConversation(original)
        fixture.store.ensureInitialized(original.id)
        assertEquals(80, fixture.store.getTimelineLoadStateFlow(original.id).value.oldestLoadedIndex)

        val prewarmed = fixture.store.readOlderTimelinePageForPrewarm(original.id)
        assertEquals(40, prewarmed.size)
        assertEquals(original.messageNodes.subList(40, 80), prewarmed)

        val hasMoreAfterFirst = fixture.store.loadOlderTimelinePage(original.id)
        assertTrue(hasMoreAfterFirst)
        assertEquals(1, fixture.store.prewarmHandoffHitCount.get())
        assertEquals(40, fixture.store.getTimelineLoadStateFlow(original.id).value.oldestLoadedIndex)
        assertEquals(120, fixture.store.getConversationFlow(original.id).value.messageNodes.size)

        // Second page without prewarm reads from DB directly without reusing the consumed cache entry.
        val hasMoreAfterSecond = fixture.store.loadOlderTimelinePage(original.id)
        assertFalse(hasMoreAfterSecond)
        assertEquals(1, fixture.store.prewarmHandoffHitCount.get())
        assertEquals(0, fixture.store.getTimelineLoadStateFlow(original.id).value.oldestLoadedIndex)
        assertEquals(original.messageNodes, fixture.store.getConversationFlow(original.id).value.messageNodes)
    }

    @Test
    fun chatSyncPersistsOnlyPeerMessagesAndDoesNotEchoOnReplay() = runBlocking {
        val f = fixture()
        val main = PersonalAgentMainSessionStore(context)
        val id = Uuid.parse(main.localMainConversationId())
        val bots = SpecialistBotStore()
        val bot = bots.create("编辑", "修改文稿")
        val botId = Uuid.parse(bot.conversationId)
        f.repo.insertConversation(conversation(1).copy(id = id))
        f.repo.insertConversation(conversation(1).copy(id = botId))
        val prefs = PreferenceDataStoreFactory.create(scope = f.scope) {
            queueDirectory.root.resolve("sync.preferences_pb")
        }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val posted = CopyOnWriteArrayList<ChatSyncBatch>()
        val queries = CopyOnWriteArrayList<String>()
        val now = System.currentTimeMillis()
        server.createContext("/v2/sync/messages") { ex ->
            val body = if (ex.requestMethod == "POST") {
                val batch = Json.decodeFromString<ChatSyncBatch>(ex.requestBody.bufferedReader().readText())
                posted.add(batch)
                val results = batch.messages.joinToString {
                    when (it.text) {
                        "拒收" -> """{"clientMessageId":"${it.clientMessageId}","status":"rejected","reason":"invalid"}"""
                        "重试" -> if (posted.size == 3) """{"clientMessageId":"${it.clientMessageId}","status":"retry"}"""
                            else """{"clientMessageId":"${it.clientMessageId}","status":"deduplicated","seq":11}"""
                        else -> """{"clientMessageId":"${it.clientMessageId}","status":"accepted","seq":10}"""
                    }
                }
                val accepted = batch.messages.count { it.text !in setOf("拒收", "重试") }
                val deduplicated = if (posted.size == 4) 1 else 0
                """{"accepted":$accepted,"deduplicated":$deduplicated,"latestSeq":11,"results":[$results]}"""
            } else {
                queries.add(ex.requestURI.rawQuery)
                val peer = """{"seq":208,"originDeviceId":"ios","originDeviceName":"iPhone","clientMessageId":"a","conversationKey":"primary","role":"assistant","text":"来自外端","attachmentPlaceholders":[],"createdAtMs":$now}"""
                val botReply = peer.replace("primary", "bot:${bot.id}").replace("\"a\"", "\"bot-msg\"")
                val expired = peer.replace("$now", "1").replace("\"a\"", "\"old\"")
                if (ex.requestURI.rawQuery.endsWith("limit=1")) {
                    """{"items":[],"nextSeq":1,"latestSeq":210,"hasMore":true}"""
                } else {
                    """{"items":[$peer,$peer,$botReply,$expired,${peer.replace("ios", "local")}],"nextSeq":210,"latestSeq":210,"hasMore":false}"""
                }
            }
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(if (ex.requestHeaders.getFirst("Authorization") == "Bearer test") 200 else 401, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = MacGatewayClient(listOf("127.0.0.1"), server.address.port, "unused", "test", scheme = "http")
            val target = MemorySyncTarget("gw", "local", client)
            val sync = ChatSyncConversations(f.store, f.repo, main, bots)
            sync.sync(prefs, target, now) { true }
            val stored = f.repo.getConversationById(id)!!.currentMessages
            assertEquals(2, stored.size)
            assertEquals("iPhone", stored.last().syncOrigin?.originDeviceName)
            assertEquals(stored, f.store.getConversationFlow(id).value.currentMessages)
            assertEquals(setOf("primary", "bot:${bot.id}"), posted.single().messages.map { it.conversationKey }.toSet())
            val next = MessageNode.of(UIMessage.user("新消息"))
            f.store.appendUserNode(id, next)
            sync.enqueue(prefs, target, id, next)
            sync.sync(prefs, target, now) { false }
            sync.sync(prefs, target, now) { true }
            assertEquals("新消息", posted.last().messages.single().text)
            assertEquals(listOf("afterSeq=0&limit=1", "afterSeq=10&limit=200", "afterSeq=210&limit=200"), queries)
            assertEquals(3, f.repo.getConversationById(id)!!.currentMessages.size)
            assertEquals("bot-msg", f.repo.getConversationById(botId)!!.currentMessages.last().syncOrigin?.clientMessageId)
            for (text in listOf("正常", "拒收", "重试")) {
                val node = MessageNode.of(UIMessage.user(text))
                f.store.appendUserNode(id, node)
                sync.enqueue(prefs, target, id, node)
            }
            repeat(3) { sync.sync(prefs, target, now) { true } }
            assertEquals(4, posted.size)
            assertEquals(setOf("正常", "拒收", "重试"), posted[2].messages.map { it.text }.toSet())
            assertEquals("重试", posted[3].messages.single().text)

            // Queue in reverse chronological order, spanning more than one HTTP batch.
            val offline = List(53) { index ->
                val at = kotlin.time.Instant.fromEpochMilliseconds(now + 1000L + index).toLocalDateTime(TimeZone.currentSystemDefault())
                MessageNode.of(UIMessage.user("离线$index").copy(createdAt = at))
            }
            f.store.updateConversationState(id) { it.copy(messageNodes = it.messageNodes + offline) }
            f.store.persistCurrentWindow(id)
            offline.asReversed().forEach { sync.enqueue(prefs, target, id, it) }
            sync.sync(prefs, target, now) { true }
            assertEquals(listOf(50, 3), posted.drop(4).map { it.messages.size })
            assertEquals(offline.map { it.currentMessage.toText() }, posted.drop(4).flatMap { it.messages }.map { it.text })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun chatSyncMergesBeyondLoadedWindowAndLeavesActiveTailTogether() = runBlocking {
        val f = fixture()
        fun at(ms: Long) = kotlin.time.Instant.fromEpochMilliseconds(ms).toLocalDateTime(TimeZone.currentSystemDefault())
        val past = List(90) { i -> MessageNode.of(UIMessage.user("历史$i").copy(createdAt = at(100L + i * 10))) }
        val anchor = MessageNode.of(UIMessage.user("本机请求").copy(createdAt = at(1100)))
        val tool = UIMessagePart.Tool("call", "read", "{}", approvalState = ToolApprovalState.Pending)
        val waiting = MessageNode.of(UIMessage.assistant("").copy(parts = listOf(tool), createdAt = at(1300)))
        val original = conversation(0).copy(messageNodes = past + anchor + waiting)
        f.repo.insertConversation(original)
        f.store.ensureInitialized(original.id)
        assertTrue(f.store.getTimelineLoadStateFlow(original.id).value.oldestLoadedIndex > 0)
        fun peer(ms: Long) = ChatSyncMessage("m$ms", "primary", "user", "外端$ms", emptyList(), ms,
            originDeviceId = "peer").remoteNode("local")!!
        val incoming = listOf(peer(115), peer(675), peer(1200))
        assertEquals(DialogueNodeAppendResult.Inserted, f.store.insertSyncedHistory(original.id, incoming) { true })
        val stored = f.repo.getConversationById(original.id)!!.messageNodes
        assertEquals(past.take(2) + incoming[0] + past.subList(2, 58) + incoming[1] + past.drop(58) +
            incoming[2] + anchor + waiting, stored)
        assertEquals(stored, f.store.getConversationFlow(original.id).value.messageNodes)
        assertEquals(DialogueNodeAppendResult.AlreadyPresent, f.store.insertSyncedHistory(original.id, incoming) { true })
    }

    @Test
    fun proactiveActKeepsActiveConversationAndSendsToOriginalOwner() = runBlocking {
        val f = fixture()
        val prefs = PreferenceDataStoreFactory.create(scope = f.scope) { queueDirectory.root.resolve("card.preferences_pb") }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v2/") { ex ->
            val body = when (ex.requestURI.path) {
                "/v2/dialogue/messages" -> {
                    val sent = Json.parseToJsonElement(ex.requestBody.bufferedReader().readText()).jsonObject
                    val request = sent.getValue("requestId")
                    val owner = sent.getValue("conversationId")
                    """{"eventId":$request,"requestId":$request,"conversationId":$owner,"topicId":$owner,"state":"consumed"}"""
                }
                "/v2/dialogue/events" -> """{"items":[],"nextCursor":0}"""
                else -> """{"ok":true,"action":"replied","applied":true}"""
            }
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val conn = MacGatewayConnection("gw", "Cloud", listOf("127.0.0.1"), server.address.port, "unused", "local", GatewayEndpointRole.CLOUD)
            val secrets = SecretStore(SharedPrefsSecretStoreBackend(context, "card-test"), object : SecretCipher {
                override fun encrypt(plaintext: String) = plaintext
                override fun decrypt(stored: String) = stored
            })
            GatewayTokenVault(secrets).write("gw", "test")
            prefs.edit { it[stringPreferencesKey("connection")] = Json.encodeToString(conn) }
            val client = MacGatewayClient(conn.addrs, conn.port, conn.fingerprint, "test", scheme = "http")
            val gateway = MacGatewayRepository(
                context, f.scope, secretStore = secrets, dataStore = prefs, foregroundFlow = MutableStateFlow(false),
                clientFactory = { _, _ -> client }, localDeviceNameProvider = { "Android" },
            )
            gateway.sendCloudMessage("active", "前台消息")
            val dao = database.proactiveCardDao()
            val proactive = CloudProactiveRepository(dao, gateway, ProactiveDeliveryReceipts(dao, null))
            val card = ProactiveCard("gw", "local", "event", "signal", 1, "新进展",
                ProactiveEventMeta("signal", "topic", "OPEN_LOOP", "提醒", ownerConversationId = "owner"), 100)
            assertTrue(proactive.act(card, "active"))
            val state = gateway.cloudDialogueState.value
            assertEquals("active", state.activeConversationId)
            assertEquals("owner", state.submissions.single { it.text == card.buildActPrompt() }.conversationId)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun chatSyncAndMemorySseRespectIndependentGatewaySwitches() = runBlocking {
        val f = fixture()
        val main = PersonalAgentMainSessionStore(context)
        f.repo.insertConversation(conversation(0).copy(id = Uuid.parse(main.localMainConversationId())))
        val prefs = PreferenceDataStoreFactory.create(scope = f.scope) { queueDirectory.root.resolve("sse.preferences_pb") }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = Channel<String>(Channel.UNLIMITED)
        server.createContext("/v2/") { ex ->
            val body = when (ex.requestURI.path) {
                "/v2/sync/messages" -> """{"items":[],"nextSeq":0,"latestSeq":0,"hasMore":false}"""
                "/v2/memory/changes" -> """{"items":[],"nextRev":0}"""
                else -> return@createContext ex.close()
            }
            requests.trySend(ex.requestMethod + " " + ex.requestURI.path)
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val conn = MacGatewayConnection("gw", "Cloud", listOf("127.0.0.1"), server.address.port, "unused", "local", GatewayEndpointRole.CLOUD)
            val secrets = SecretStore(SharedPrefsSecretStoreBackend(context, "sse-test"), object : SecretCipher {
                override fun encrypt(plaintext: String) = plaintext
                override fun decrypt(stored: String) = stored
            })
            GatewayTokenVault(secrets).write("gw", "test")
            prefs.edit { it[stringPreferencesKey("connection")] = Json.encodeToString(conn) }
            val client = MacGatewayClient(conn.addrs, conn.port, conn.fingerprint, "test", scheme = "http")
            val gateway = MacGatewayRepository(
                context, f.scope, secretStore = secrets, dataStore = prefs, foregroundFlow = MutableStateFlow(false),
                clientFactory = { _, _ -> client }, localDeviceNameProvider = { "Android" },
                chatSync = ChatSyncConversations(f.store, f.repo, main, SpecialistBotStore()),
                memoryRepository = MemoryRepository(database.memoryDao(), database.memoryCandidateDao(), database.memoryEventDao(), database),
            )
            gateway.awaitReady()
            suspend fun event(type: String, origin: String? = null) {
                val data = if (origin == null) "{}" else """{"payload":{"originDeviceId":"$origin"}}"""
                gateway.handleStreamEvent(client, checkNotNull(SseFrameParser.decodeEnvelope(SseRawFrame(event = type, data = data))))
            }
            suspend fun expect(path: String) = assertEquals("GET $path", withTimeout(5000) { requests.receive() })
            assertFalse(gateway.state.value.cloudChatSyncEnabled)
            assertFalse(gateway.state.value.cloudFullMemorySyncEnabled)
            event("chat.sync")
            event("memory.sync")
            assertTrue(gateway.setCloudChatSyncEnabled(true))
            expect("/v2/sync/messages")
            event("memory.sync")
            event("chat.sync", "local")
            assertNull(withTimeoutOrNull(250) { requests.receive() })
            event("chat.sync", "peer")
            expect("/v2/sync/messages")
            assertTrue(gateway.setCloudChatSyncEnabled(false))
            assertTrue(gateway.setCloudFullMemorySyncEnabled(true))
            expect("/v2/memory/changes")
            event("chat.sync")
            event("memory.sync", "local")
            assertNull(withTimeoutOrNull(250) { requests.receive() })
            event("memory.sync", "peer")
            expect("/v2/memory/changes")
            assertTrue(requests.tryReceive().isFailure)
        } finally {
            server.stop(0)
        }
    }

    private fun fixture(
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        settings: MutableStateFlow<Settings> = MutableStateFlow(Settings()),
        isMainConversation: (Uuid) -> Boolean = { false },
    ): Fixture {
        val gate = SyncRestoreWriteGate()
        val repo = conversationRepository(gate)
        val aggregator = ReflectionFixture.allocate<SettingsAggregator>()
        ReflectionFixture.set(aggregator, "_settingsFlow", settings)
        val files = FilesManager(context, FilesRepository(database.managedFileDao()), AppScope(), gate)
        val pendingDirectory = queueDirectory.newFolder()
        val pendingStore = PendingMessageStore(object : ContextWrapper(context) {
            override fun getFilesDir() = pendingDirectory
        }, Json)
        val queue = PendingMessageQueue(scope, pendingStore, gate)
        val store = ConversationStore(repo, aggregator, scope, files, queue, ChatErrorStore(), gate, isMainConversation)
        return Fixture(store, queue, repo, gate, scope).also(fixtures::add)
    }

    private fun conversation(size: Int): Conversation = Conversation.ofId(Uuid.random()).copy(
        title = "Conversation",
        createAt = Instant.ofEpochMilli(1_000),
        updateAt = Instant.ofEpochMilli(2_000),
        messageNodes = List(size) { MessageNode.of(UIMessage.user("Message $it")) },
    )

    private class Fixture(
        val store: ConversationStore,
        val queue: PendingMessageQueue,
        val repo: ConversationRepository,
        val gate: SyncRestoreWriteGate,
        val scope: CoroutineScope,
    ) {
        fun close() {
            store.cleanup()
            queue.cleanup()
            scope.cancel()
        }
    }
}
