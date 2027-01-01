package app.amber.core.ai

import android.app.Application
import app.amber.ai.core.Tool
import app.amber.ai.core.TokenUsage
import app.amber.ai.core.MessageRole
import app.amber.ai.provider.ImageGenerationParams
import app.amber.ai.provider.ImageModelGateway
import app.amber.ai.provider.Modality
import app.amber.ai.provider.Model
import app.amber.ai.core.ReasoningLevel
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.provider.TextModelGateway
import app.amber.ai.ui.ImageGenerationResult
import app.amber.ai.ui.MessageChunk
import app.amber.ai.ui.LOCAL_ORIGIN_LEDGER_ID
import app.amber.ai.ui.MessageOriginRef
import app.amber.ai.ui.MessageReplyTo
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessageChoice
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.ImageEncodingException
import app.amber.core.agent.runtime.AgentEventPayload
import app.amber.core.agent.runtime.AgentEventWriter
import app.amber.core.ai.generative.GenerativeWidgetCopy
import app.amber.core.ai.transformers.MessageTransformer
import app.amber.core.ai.transformers.OcrTransformer
import app.amber.feature.chat.api.ChatEventPayload
import app.amber.feature.runtime.sha256Hex
import app.amber.feature.task.AgentTaskSnapshot
import app.amber.feature.task.AgentTaskStatus
import app.amber.feature.task.AgentTaskStore
import app.amber.core.context.AgentCapabilitySnapshotBuilder
import app.amber.core.context.CompactLifecycleStatus
import app.amber.core.context.CompactSummaryPayloads
import app.amber.core.context.ConversationCompact
import app.amber.core.context.ConversationContextEngine
import app.amber.core.context.ConversationContextRepository
import app.amber.core.infra.AppScope
import app.amber.agent.data.db.entity.MemoryEntity
import app.amber.core.memory.recall.MemoryRecallStore
import app.amber.feature.subagent.toIsolatedSubAgentSettings
import app.amber.core.model.AMBER_AGENT_ID
import app.amber.core.model.Conversation
import app.amber.core.model.MessageNode
import app.amber.core.memory.store.MemoryRepository
import app.amber.core.settings.AgentRuntimeSetting
import app.amber.core.settings.ContextCompactionSetting
import app.amber.core.settings.GenerativeUiSetting
import app.amber.core.settings.Settings
import app.amber.core.settings.toCompactPolicy
import app.amber.core.settings.ModelGroupSessionDefault
import app.amber.feature.prompts.AgentSoulStore
import app.amber.feature.prompts.AgentPromptConfigRepository
import app.amber.feature.runtime.DurableRuntimeTestBase
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import kotlinx.coroutines.flow.collect
import app.amber.ai.provider.providers.openai.ResponseAPI
import app.amber.ai.provider.OpenAIAuthMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Wire-attempt isolation of the round verdict: [ChatGenerationRoundEngine]
 * must decide `outputLimitReached` from the finish_reason of the wire attempt
 * whose output is actually ADOPTED — a truncation reported by a failed or
 * abandoned attempt (retry / Generative-UI repair / vision fallback) must
 * never leak into the verdict. The production components are real; the only
 * fake is the provider gateway boundary.
 */
@OptIn(ExperimentalUuidApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatGenerationRoundEngineTest : DurableRuntimeTestBase() {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Scripted fake at the provider boundary: wire attempt N replays
     * `attempts[N]` — emit its chunks, then optionally throw.
     */
    private class ScriptedGateway(
        private val attempts: List<Attempt>,
        private val beforeWire: (List<UIMessage>, TextGenerationParams) -> Unit = { _, _ -> },
    ) : TextModelGateway<ProviderSetting.OpenAI>, ImageModelGateway<ProviderSetting.OpenAI> {

        data class Attempt(
            val chunks: List<MessageChunk>,
            val errorAfterChunks: Throwable? = null,
            val beforeChunks: suspend () -> Unit = {},
        )

        val received = mutableListOf<List<UIMessage>>()
        val receivedParams = mutableListOf<TextGenerationParams>()
        private var call = 0

        override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> = emptyList()

        override suspend fun complete(
            providerSetting: ProviderSetting.OpenAI,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): MessageChunk {
            beforeWire(messages, params)
            received += messages
            receivedParams += params
            val attempt = attempts.getOrNull(call++) ?: error("no script for wire attempt $call")
            attempt.beforeChunks()
            attempt.errorAfterChunks?.let { throw it }
            return attempt.chunks.single()
        }

        override suspend fun stream(
            providerSetting: ProviderSetting.OpenAI,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<MessageChunk> = flow {
            beforeWire(messages, params)
            received += messages
            receivedParams += params
            val attempt = attempts.getOrNull(call++) ?: error("no script for wire attempt $call")
            attempt.beforeChunks()
            attempt.chunks.forEach { emit(it) }
            attempt.errorAfterChunks?.let { throw it }
        }

        override suspend fun generateImage(
            providerSetting: ProviderSetting.OpenAI,
            params: ImageGenerationParams,
        ): ImageGenerationResult = error("not used")
    }

    @Test
    fun generatedImagePreviewReachesVisionOnlyOnWire() = runBlocking {
        val user = UIMessage.user("生成后检查图片")
        val conversation = conversationFor(listOf(user))
        val dir = context.filesDir.resolve("chat_images/" + conversation.id).apply { mkdirs() }
        val file = dir.resolve("output.png")
        val bitmap = android.graphics.Bitmap.createBitmap(2048, 1024, android.graphics.Bitmap.Config.ARGB_8888)
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val image = UIMessagePart.Image("file://$file")
        val receipt = UIMessagePart.Tool("gen", "generate_image", "{}", listOf(image, UIMessagePart.Text("image_uris: file://$file")))
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(receipt))
        val messages = listOf(user, message)
        val gateway = ScriptedGateway(List(2) { ScriptedGateway.Attempt(listOf(completeChunk("ok"))) })
        val writer = RecordingWriter()
        for (model in listOf(visionModel(), visionModel().copy(inputModalities = listOf(Modality.TEXT)))) {
            engine(gateway).generateRound(request(model, settings(model, providerSetting(model)), messages,
                conversation, stream = false, events = writer)) {}
        }
        val sent = gateway.received.first()
        val preview = sent.flatMap { it.parts }.filterIsInstance<UIMessagePart.Image>().single()
        assertTrue(preview.url.startsWith("data:image/jpeg;base64,"))
        val data = java.util.Base64.getDecoder().decode(preview.url.substringAfter(','))
        assertTrue(data.size in 1..524_288)
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        assertTrue(bounds.outWidth in 1..1024 && bounds.outHeight in 1..1024)
        val textOnly = gateway.received.last()
        assertFalse(textOnly.flatMap { it.parts }.any { it is UIMessagePart.Image })
        assertTrue(textOnly.flatMap { it.getTools() }.single().output.toString().contains("不支持看图"))
        assertTrue(textOnly.flatMap { it.getTools() }.single().output.toString().contains("image_uris"))
        assertTrue(writer.snapshots.none { "data:image" in it.renderedPreview })
        assertEquals(image, message.getTools().single().output.first())
        assertTrue(image.url.startsWith("file://"))

        // Capture the actual adapter requests locally.
        val bodies = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            bodies += okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            throw java.io.IOException("captured")
        }.build()
        val params = TextGenerationParams(visionModel())
        val openai = app.amber.ai.provider.providers.OpenAIProvider(client, null)
        val setting = ProviderSetting.OpenAI(apiKey = "fixture", useResponseApi = false)
        runCatching { openai.complete(setting, sent, params) }
        runCatching { openai.complete(setting.copy(useResponseApi = true), sent, params) }
        runCatching { ResponseAPI(client).streamText(setting.copy(authMode = OpenAIAuthMode.CODEX_OAUTH), sent, params).collect() }
        runCatching { app.amber.ai.provider.providers.ClaudeProvider(client, null).complete(ProviderSetting.Claude(apiKey = "fixture"), sent, params) }
        runCatching { app.amber.ai.provider.providers.GoogleProvider(client, null).complete(ProviderSetting.Google(apiKey = "fixture"), sent, params) }
        assertEquals(5, bodies.size)
        listOf("image_url", "input_image", "input_image", "base64", "inlineData").forEachIndexed { i, key ->
            assertTrue("missing $key at $i", key in bodies[i])
            assertTrue("missing preview at $i", preview.url.substringAfter(',') in bodies[i])
        }
    }

    @Test
    fun followUpReceivesGeneratedImageButNoOldScreenAndExpiresAfterAnotherUserTurn() = runBlocking {
        val user = UIMessage.user("draw")
        val conversation = conversationFor(listOf(user))
        val file = context.filesDir.resolve("chat_images/" + conversation.id + "/test.png")
        file.parentFile!!.mkdirs()
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val result = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Tool("gen", "generate_image", "{}", listOf(UIMessagePart.Image("file://$file"))),
            screenResult("old-screen"),
        ))
        val followUp = listOf(user, result, UIMessage.user("describe it"))
        val gateway = ScriptedGateway(List(2) { ScriptedGateway.Attempt(listOf(completeChunk("ok"))) })
        val model = visionModel()
        for (messages in listOf(followUp, followUp + UIMessage.assistant("ok") + UIMessage.user("next"))) {
            engine(gateway).generateRound(request(model, settings(model, providerSetting(model)), messages,
                conversation, stream = false)) {}
        }
        val images = gateway.received.map { sent -> sent.flatMap { it.parts }.filterIsInstance<UIMessagePart.Image>() }
        assertEquals(listOf(1, 0), images.map { it.size })
        assertTrue(images.first().single().url.startsWith("data:image/jpeg;base64,"))
    }

    @Test
    fun generatedPreviewOnlyUsesLatestOwnedResults() = runBlocking {
        val user = UIMessage.user("edit")
        fun result(id: String, count: Int) = UIMessage(role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(id, "generate_image", "{}", List(count) { UIMessagePart.Image("file:///outside/$id-$it.png") })))
        val history = listOf(user, result("old", 1), result("new", 5))
        val observation = withScreenCaptureForModel(history, true, user.id).last()
        val images = observation.parts.filterIsInstance<UIMessagePart.Image>()
        assertEquals(4, images.size)
        assertTrue(images.all { "new" in it.url })
        val twoTurns = listOf(user, result("previous", 3), UIMessage.user("again"), result("latest", 2))
        val recent = withScreenCaptureForModel(twoTurns, true, twoTurns[2].id).last().parts.filterIsInstance<UIMessagePart.Image>()
        assertEquals(listOf("previous-1.png", "previous-2.png", "latest-0.png", "latest-1.png"),
            recent.map { it.url.substringAfterLast('/') })
        val safe = materializeGeneratedImages(observation, context.filesDir)
        assertTrue(safe.parts.none { it is UIMessagePart.Image })
        assertTrue(safe.toText().contains("预览不可用"))
    }

    @Test
    fun scheduledProviderCopyStartsAtTriggerWithoutOlderCompactsOrMarkdown() = runBlocking {
        val rendered = UIMessagePart.Tool("old", "render_native_ui", """{"fallback":"OLD_ARGUMENT"}""",
            output = listOf(UIMessagePart.Text("OLD_SURFACE")))
        val previous = listOf(
            UIMessage.user("OLD_PROMPT <recent_bot_conversation_context>OLD_CONTEXT"), UIMessage.assistant("OLD_MARKDOWN"),
            UIMessage.user("OLD_UNCOMPRESSED"), UIMessage.assistant("OLD_TEXT").let { it.copy(parts = it.parts + rendered) },
        )
        val trigger = UIMessage.user("run").copy(parts = listOf(
            UIMessagePart.Text("CURRENT_TRIGGER", buildJsonObject { put("cron_task_id", "task") }),
        ))
        val inputs = previous + trigger + UIMessage.assistant("CURRENT_RESULT") + UIMessage.user("CURRENT_STEER")
        val conversation = conversationFor(inputs)
        contextRepository().insertCompact(ConversationCompact(
            id = "old-summary", conversationId = conversation.id.toString(), summary = validHandoff("OLD_COMPACT"),
            level = 1, sourceStartIndex = 0, sourceEndIndex = 1, sourceMessageIds = previous.take(2).map { it.id.toString() },
            tokenEstimate = 120, createdAt = 1, updatedAt = 1, status = "completed",
        ))
        val model = visionModel()
        val gateway = ScriptedGateway(List(2) { ScriptedGateway.Attempt(listOf(completeChunk("Ready"))) })
        val engine = engine(gateway)
        val settings = archiveSettings(model)
        var emitted = emptyList<UIMessage>()
        engine.generateRound(request(model, settings, inputs, conversation, stream = false, firstTurnUserId = trigger.id)) {
            emitted = it.messages
        }
        val sent = gateway.received.single().joinToString("\n") { it.toText() }
        assertFalse(sent.contains("OLD_"))
        for (value in listOf("CURRENT_TRIGGER", "CURRENT_RESULT", "CURRENT_STEER")) assertTrue(sent.contains(value))
        assertEquals(inputs, emitted.take(inputs.size))
        engine.generateRound(request(model, settings, inputs, conversation, stream = false)) {}
        val ordinary = gateway.received.last().joinToString("\n") { it.toText() }
        assertTrue(ordinary.contains("OLD_COMPACT"))
        assertTrue(ordinary.contains("OLD_TEXT"))
    }

    private fun visionModel() = Model(
        modelId = "engine-test-model",
        displayName = "Engine Test Model",
        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        contextWindowTokens = 128_000,
    )

    private fun providerSetting(model: Model) = ProviderSetting.OpenAI(
        id = Uuid.random(),
        name = "Engine Test OpenAI",
        models = listOf(model),
        baseUrl = "https://api.openai.com/v1",
    )

    private fun settings(model: Model, provider: ProviderSetting.OpenAI) = Settings(
        providers = listOf(provider.copy(models = listOf(model))),
        systemPrompt = "You are the engine test assistant.",
        agentRuntime = AgentRuntimeSetting(
            agentSoulMarkdown = "",
            enableRecentChatsReference = false,
            enableCoreMemory = false,
            enableShortTermMemory = false,
            enableLongTermMemory = false,
            generativeUi = GenerativeUiSetting(enabled = false),
            contextCompaction = ContextCompactionSetting(enabled = false),
        ),
    )

    private fun providerCatalog(gateway: ScriptedGateway) = ProviderCatalog(
        openAIProvider = app.amber.ai.provider.providers.OpenAIProvider(OkHttpClient(), context),
        googleProvider = app.amber.ai.provider.providers.GoogleProvider(OkHttpClient(), context),
        claudeProvider = app.amber.ai.provider.providers.ClaudeProvider(OkHttpClient(), context),
        openAITextGateway = gateway,
        openAIImageGateway = gateway,
    )

    @Test
    fun isolatedSubAgentRoundPreservesMainResidentUsage() = runBlocking {
        val model = visionModel()
        val base = settings(model, providerSetting(model))
        val parent = base.copy(agentRuntime = base.agentRuntime.copy(
            enableCoreMemory = true,
            memoryRecall = base.agentRuntime.memoryRecall.copy(residentBudget = 2000),
        ))
        val content = "甲".repeat(2200)
        database.memoryDao().insertMemory(MemoryEntity(assistantId = "__global__", scope = "core", content = content))
        val store = memoryStore()
        val gateway = ScriptedGateway(List(2) { ScriptedGateway.Attempt(listOf(completeChunk("Ready"))) })
        val engine = engine(gateway, memoryRecallStore = store)
        engine.generateRound(request(model, parent, listOf(UIMessage.user("Main")), stream = false)) {}
        val usage = requireNotNull(store.residentUsage.value)
        assertTrue(usage.overBudget)
        assertTrue(gateway.received.first().any { content in it.toText() })

        engine.generateRound(request(model, parent.toIsolatedSubAgentSettings(), listOf(UIMessage.user("Isolated")),
            stream = false, isolateAgentPersona = true)) {}
        assertTrue(gateway.received[1].none { content in it.toText() })
        assertEquals(usage, store.residentUsage.value)
    }

    private fun memoryStore() = MemoryRecallStore(
        MemoryRepository(
            memoryDAO = database.memoryDao(),
            candidateDAO = database.memoryCandidateDao(),
            eventDAO = database.memoryEventDao(),
            appDatabase = database,
        )
    )

    private fun engine(
        gateway: ScriptedGateway,
        providerCatalog: ProviderCatalog = providerCatalog(gateway),
        agentSoulStore: AgentSoulStore? = null,
        contextEngine: ConversationContextEngine = contextEngine(providerCatalog),
        memoryRecallStore: MemoryRecallStore = memoryStore(),
    ): ChatGenerationRoundEngine {
        val conversationRepo = conversationRepository()
        return ChatGenerationRoundEngine(
            context = context,
            providerCatalog = providerCatalog,
            json = json,
            memoryRecallStore = memoryRecallStore,
            conversationRepo = conversationRepo,
            aiLoggingManager = AILoggingManager(),
            conversationContextEngine = contextEngine,
            agentSoulStore = agentSoulStore,
        )
    }

    private fun contextRepository() = ConversationContextRepository(
        compactDAO = database.conversationCompactDao(),
        eventDAO = database.conversationContextEventDao(),
        conversationRepository = conversationRepository(),
    )

    private fun contextEngine(
        catalog: ProviderCatalog,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        taskStore: AgentTaskStore? = null,
    ) = ConversationContextEngine(
        providerCatalog = catalog,
        json = json,
        contextRepository = contextRepository(),
        appScope = AppScope(),
        capabilitySnapshotBuilder = AgentCapabilitySnapshotBuilder(taskStore),
        promptConfigRepository = AgentPromptConfigRepository(context),
        context = context,
        ioDispatcher = dispatcher,
    )

    private suspend fun request(
        model: Model,
        settings: Settings,
        messages: List<UIMessage>,
        conversation: Conversation? = null,
        stream: Boolean = true,
        tools: List<Tool> = emptyList(),
        transformers: List<MessageTransformer> = emptyList(),
        events: AgentEventWriter? = null,
        firstTurnUserId: Uuid? = messages.lastOrNull { it.role == MessageRole.USER }?.id,
        specialistBotPrompt: String? = null,
        isolateAgentPersona: Boolean = false,
    ): GenerationRoundRequest {
        val resolvedConversation = conversation ?: conversationFor(messages)
        return GenerationRoundRequest(
            settings = settings.toGenerationSettings(model, specialistBotPrompt, isolateAgentPersona),
            messages = messages,
            transformers = transformers,
            model = model,
            tools = tools,
            memories = emptyList(),
            stream = stream,
            processingStatus = MutableStateFlow(null),
            conversation = resolvedConversation,
            speculativeRunner = null,
            loopBudgetPrompt = "",
            responsesResume = null,
            events = events,
            runId = if (events != null) "complete-attempt-test" else null,
            stepIndex = if (events != null) 3 else -1,
            durablePath = events != null,
            firstTurnUserId = firstTurnUserId,
        )
    }

    @Test
    fun `long screen history stays off the wire and current tool pairs keep only the latest frame`() = runBlocking {
        val oldUser = UIMessage.user("Older task")
        val oldScreen = UIMessage.assistant("PRIVATE PROCESS " + "x".repeat(240_000))
            .copy(virtualScreenRunId = "old-screen-task")
        val oldAnswer = "Old confirmed result " + "r".repeat(2_000) + " with its final detail."
        val finishedScreen = UIMessage.assistant(oldAnswer)
            .copy(virtualScreenRunId = "old-screen-task", virtualScreenResult = true)
        val oldTool = screenResult("old-tool-frame")
        val userImage = "https://example.com/user-upload.jpg"
        val current = UIMessage.user("Continue from the current observation").let {
            it.copy(parts = it.parts + UIMessagePart.Image(userImage))
        }
        val screen = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(screenResult("current-old-frame"), screenResult("current-latest-frame")),
        )
        val messages = listOf(
            oldUser, oldScreen, finishedScreen, screen.copy(parts = listOf(oldTool)), current, screen.copy(id = Uuid.random()),
            UIMessage.user("Compare this with my upload"),
        )
        val model = visionModel().copy(contextWindowTokens = 12_000)
        val gateway = ScriptedGateway(listOf(ScriptedGateway.Attempt(listOf(completeChunk("Ready")))))
        val configured = archiveSettings(model)
        val conversation = conversationFor(messages)
        val tasks = AgentTaskStore(context, json)
        val active = AgentTaskSnapshot(
            taskId = "active-screen", type = "terminal", title = "Running in background",
            sourceConversationId = conversation.id.toString(), status = AgentTaskStatus.RUNNING, createdAtMs = 1L,
        )
        tasks.upsert(active)
        tasks.upsert(active.copy(taskId = "other-conversation", sourceConversationId = Uuid.random().toString()))
        val engine = engine(gateway, contextEngine = contextEngine(providerCatalog(gateway), taskStore = tasks))
        engine.generateRound(request(model, configured, messages, conversation, stream = false, firstTurnUserId = current.id)) {}

        val sent = gateway.received.single()
        assertTrue(sent.any { "active-screen" in it.toText() })
        assertFalse(sent.any { "other-conversation" in it.toText() })
        assertFalse(sent.any { "PRIVATE PROCESS" in it.toText() })
        assertTrue(sent.any { oldAnswer in it.toText() })
        assertTrue(sent.any { "Source message:" in it.toText() })
        assertFalse(sent.any { message -> message.getTools().any { it.toolCallId == oldTool.toolCallId } })
        assertEquals(2, sent.flatMap { it.getTools() }.count { it.isExecuted })
        val frames = sent.flatMap { it.parts }.filterIsInstance<UIMessagePart.Image>()
        assertEquals(listOf(userImage, "https://example.com/current-latest-frame.jpg"), frames.map { it.url })
        assertTrue(sent.any { it.id == current.id })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `archive and manual compaction share their respective deadlines with chat unblocked`() = runBlocking {
        val clock = TestCoroutineScheduler()
        val archiveCalls = ScriptedGateway(
            listOf(
                ScriptedGateway.Attempt(listOf(completeChunk("Incomplete")), beforeChunks = { delay(30_000) }),
                ScriptedGateway.Attempt(emptyList(), beforeChunks = { awaitCancellation() }),
                ScriptedGateway.Attempt(emptyList(), beforeChunks = { awaitCancellation() }),
            )
        )
        val contextEngine = contextEngine(providerCatalog(archiveCalls), StandardTestDispatcher(clock))
        val messages = archiveHistory()
        val conversation = conversationFor(messages)
        val previous = ConversationCompact(
            id = "previous-ready",
            conversationId = conversation.id.toString(),
            summary = validHandoff("Previous durable commitment"),
            level = 1,
            sourceStartIndex = 0,
            sourceEndIndex = 1,
            sourceMessageIds = messages.take(2).map { it.id.toString() },
            tokenEstimate = 120,
            createdAt = 1,
            updatedAt = 1,
            status = "completed",
        )
        contextRepository().insertCompact(previous)
        val model = visionModel().copy(contextWindowTokens = 12_000)
        val configured = archiveSettings(model)
        val job = requireNotNull(contextEngine.scheduleArchive(
            conversation.id, configured, EmptyCoroutineContext, { conversation }, { true },
        ))
        waitForArchive(clock) { archiveCalls.received.size == 1 }
        assertNull(contextEngine.scheduleArchive(
            conversation.id, configured, EmptyCoroutineContext, { conversation }, { error("duplicate job") },
        ))

        val mainCalls = ScriptedGateway(listOf(ScriptedGateway.Attempt(listOf(completeChunk("Ready")))))
        val followup = UIMessage.user("你还记得之前答应了什么吗？")
        withTimeout(5_000) {
            engine(mainCalls, contextEngine = contextEngine).generateRound(
                request(model, configured, messages + followup, conversation, stream = false),
            ) {}
        }
        assertTrue(mainCalls.received.single().any { "Previous durable commitment" in it.toText() })
        assertTrue(contextEngine.compactLifecycleStates.value.isEmpty())

        clock.advanceTimeBy(30_000)
        waitForArchive(clock) { archiveCalls.received.size == 2 }
        val manual = async(StandardTestDispatcher(clock)) {
            contextEngine.compactConversation(
                conversation = conversation,
                settings = configured,
                policy = configured.agentRuntime.contextCompaction.toCompactPolicy(),
                force = true,
            )
        }
        clock.runCurrent()
        assertTrue(contextEngine.compactLifecycleStates.value.isEmpty())
        clock.advanceTimeBy(14_999)
        assertTrue(job.isActive)
        clock.advanceTimeBy(1)
        waitForArchive(clock) { job.isCompleted }
        assertFalse(job.isCancelled)
        waitForArchive(clock) { archiveCalls.received.size == 3 }
        assertEquals(CompactLifecycleStatus.COMPACTING, contextEngine.compactLifecycleStates.value[conversation.id.toString()]?.status)
        clock.advanceTimeBy(30_000)
        waitForArchive(clock) { manual.isCompleted }
        assertTrue(manual.await().error.orEmpty().contains("45 seconds"))
        assertEquals(CompactLifecycleStatus.FAILED, contextEngine.compactLifecycleStates.value[conversation.id.toString()]?.status)
        assertEquals(listOf(previous.id), contextRepository().getCompacts(conversation.id).map { it.id })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `archive requires memory extraction and skips its checkpoint on summary retry in a later turn`() = runBlocking {
        val clock = TestCoroutineScheduler()
        val messages = archiveHistory()
        val calls = ScriptedGateway(
            listOf(
                ScriptedGateway.Attempt(listOf(completeChunk(validHandoff("Invented source")))),
                ScriptedGateway.Attempt(listOf(completeChunk("Still incomplete"))),
                ScriptedGateway.Attempt(listOf(completeChunk(validHandoff("Old commitment, source available", messages.first().id.toString())))),
            )
        )
        val contextEngine = contextEngine(providerCatalog(calls), StandardTestDispatcher(clock))
        val conversation = conversationFor(messages)
        val model = visionModel().copy(contextWindowTokens = 12_000)
        val configured = archiveSettings(model)
        suspend fun archive(extract: suspend (List<UIMessage>) -> Boolean) {
            val job = requireNotNull(contextEngine.scheduleArchive(
                conversation.id, configured, EmptyCoroutineContext, { conversation }, extract,
            ))
            waitForArchive(clock) { job.isCompleted }
        }

        archive { false }
        assertTrue(calls.received.isEmpty())
        assertTrue(contextRepository().getCompacts(conversation.id).isEmpty())

        var extractedIds = emptyList<Uuid>()
        archive { batch -> extractedIds = batch.map { it.id }; true }
        assertEquals(messages.dropLast(2).map { it.id }, extractedIds)
        assertEquals(2, calls.received.size)
        assertTrue(contextRepository().getCompacts(conversation.id).isEmpty())

        archive { error("The same source has already been extracted") }
        val ready = contextRepository().getCompacts(conversation.id).single()
        assertEquals(extractedIds.map { it.toString() }, ready.sourceMessageIds)
        assertTrue(CompactSummaryPayloads.isBackgroundArchive(ready.summary))
        assertTrue(CompactSummaryPayloads.hasArchiveHandoff(ready.summary, ready.sourceMessageIds.toSet(), emptySet()))
        assertTrue(contextEngine.compactLifecycleStates.value.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `archive does not resurrect a handoff invalidated while its successor streamed`() = runBlocking {
        val clock = TestCoroutineScheduler()
        val messages = archiveHistory()
        val conversation = conversationFor(messages)
        val repo = contextRepository()
        val previousId = messages.first().id.toString()
        repo.insertCompact(ConversationCompact(
            id = "previous-invalidated", conversationId = conversation.id.toString(),
            summary = validHandoff("Prior commitment", previousId), level = 1,
            sourceStartIndex = 0, sourceEndIndex = 1, sourceMessageIds = messages.take(2).map { it.id.toString() },
            tokenEstimate = 120, createdAt = 1, updatedAt = 1, status = "completed",
        ))
        val gateway = ScriptedGateway(listOf(ScriptedGateway.Attempt(
            listOf(completeChunk(validHandoff("Carried prior commitment", previousId))),
            beforeChunks = { repo.invalidateCompacts(conversation.id, "message_edited") },
        )))
        val engine = contextEngine(providerCatalog(gateway), StandardTestDispatcher(clock))
        val job = requireNotNull(engine.scheduleArchive(
            conversation.id, archiveSettings(visionModel().copy(contextWindowTokens = 12_000)),
            EmptyCoroutineContext, { conversation }, { true },
        ))
        waitForArchive(clock) { job.isCompleted }
        assertEquals(1, gateway.received.size)
        assertTrue(repo.getCompacts(conversation.id).isEmpty())
    }

    private fun archiveSettings(model: Model): Settings {
        val base = settings(model, providerSetting(model))
        return base.copy(
            chatModelId = model.id,
            agentRuntime = base.agentRuntime.copy(
                contextCompaction = ContextCompactionSetting(precompactRatio = 0.15f, keepRecentTurns = 1),
            ),
        )
    }

    private fun archiveHistory() = (1..4).flatMap { turn ->
        listOf(UIMessage.user("Turn $turn " + "a".repeat(4_000)), UIMessage.assistant("Resolved point $turn"))
    }

    private fun validHandoff(commitment: String, sourceId: String = "source-example") = buildJsonObject {
        put("schema_version", 2)
        put("timeline_summary", "The request was recorded. The earlier options were considered. One decision is pending. The conversation can continue.")
        put("handoff_markdown", """
            ## Open Commitments
            - $commitment [message:$sourceId]

            ## Decisions Awaiting Confirmation
            None.

            ## Active Tasks
            None.
        """.trimIndent())
    }.toString()

    private suspend fun waitForArchive(clock: TestCoroutineScheduler, ready: () -> Boolean) {
        withTimeout(5_000) {
            while (!ready()) {
                clock.runCurrent()
                if (!ready()) delay(5)
            }
        }
    }

    private fun screenResult(id: String) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "screen_screenshot",
        input = "{}",
        output = listOf(UIMessagePart.Image("https://example.com/$id.jpg")),
    )

    @Test
    fun `provider receives exactly the turn persona and retains execution rules`() = runBlocking {
        val model = visionModel()
        val base = settings(model, providerSetting(model))
        val settings = base.copy(agentRuntime = base.agentRuntime.copy(agentSoulMarkdown = "honest execution"))
        val gateway = ScriptedGateway(List(2) { ScriptedGateway.Attempt(listOf(completeChunk("ok"))) })
        val soul = AgentSoulStore(storageFile = null).apply { update(displayName = "主角", soulMarkdown = "主角口吻") }
        val engine = engine(gateway, agentSoulStore = soul)
        val specialistPrompt = "<specialist_bot_instructions>日程专员</specialist_bot_instructions>"
        for (role in listOf(specialistPrompt, null)) {
            engine.generateRound(request(model, settings, listOf(UIMessage.user("看看今天")), stream = false, specialistBotPrompt = role)) {}
            val system = gateway.received.last().filter { it.role == MessageRole.SYSTEM }.joinToString { it.toText() }
            assertTrue("honest execution" in system)
            assertEquals(role != null, specialistPrompt in system)
            assertEquals(role == null, "<agent_soul_persona>" in system)
        }
    }

    @Test
    fun `quoted turn and steer reach only the active provider input and never rewrite history`() = runBlocking {
        val id = Uuid.random()
        val local = UIMessage.assistant("原句带 \"引号\"")
        val remoteRef = MessageOriginRef(id.toString(), "cloud-main", "event-2")
        val remote = UIMessage.assistant("同一网关的原句").copy(originRef = remoteRef, originGatewayId = "gateway-a")
        val other = UIMessage.assistant("另一个网关").copy(originRef = remoteRef, originGatewayId = "gateway-b")
        val localReply = MessageReplyTo(id.toString(), LOCAL_ORIGIN_LEDGER_ID, local.id.toString(), preview = "伪造缓存")
        val remoteReply = MessageReplyTo(id.toString(), "cloud-main", "event-2", targetGatewayId = "gateway-a")
        val old = UIMessage.user("旧引用").copy(replyTo = remoteReply)
        val active = UIMessage.user("解释这句").copy(replyTo = localReply)
        val steer = UIMessage.user("再比较这句").copy(replyTo = remoteReply)
        val conversation = Conversation.ofId(id).copy(messageNodes = listOf(local, remote, other, old, active, steer).map { MessageNode.of(it) })
        conversationRepository().insertConversation(conversation)

        val model = visionModel()
        val config = settings(model, providerSetting(model))
        val gateway = ScriptedGateway(List(2) { ScriptedGateway.Attempt(listOf(completeChunk("完成"))) })
        val engine = engine(gateway)
        val writer = RecordingWriter()
        var emitted = emptyList<UIMessage>()
        val inputs = listOf(old, active, steer)
        engine.generateRound(request(model, config, inputs, conversation, stream = false, events = writer, firstTurnUserId = active.id)) {
            emitted = it.messages
        }
        val sent = gateway.received.single()
        val parts = sent.single { it.role == MessageRole.USER }.parts.filterIsInstance<UIMessagePart.Text>()
        assertEquals("旧引用\n\n解释这句\n\n再比较这句", parts.first().text)
        val quotes = parts.drop(1).map { json.parseToJsonElement(it.text).jsonObject.getValue("replyTo").jsonObject }
        assertEquals(listOf("原句带 \"引号\"", "同一网关的原句"), quotes.map { it.getValue("preview").jsonPrimitive.content })
        assertTrue(quotes.all { it.getValue("role").jsonPrimitive.content == "assistant" })
        assertEquals(inputs, emitted.filter { it.role == MessageRole.USER })
        assertTrue(sent.filter { it.role == MessageRole.SYSTEM }.none { it.toText().contains("同一网关的原句") })
        assertFalse(writer.snapshots.single().renderedPreview.contains("同一网关的原句"))

        engine.generateRound(request(model, config, emitted + UIMessage.user("新的问题"), conversation, stream = false)) {}
        assertFalse(gateway.received.last().any { it.toText().contains("\"replyTo\"") })
    }

    @Test
    fun `absent revoked cross-scope and ineligible targets expose no quote preview`() = runBlocking {
        val id = Uuid.random()
        val target = UIMessage.assistant("target")
        val system = UIMessage.system("system target")
        val ref = MessageReplyTo(id.toString(), LOCAL_ORIGIN_LEDGER_ID, target.id.toString(), preview = "cached preview")
        val users = listOf(
            ref.copy(conversationId = Uuid.random().toString()),
            ref.copy(eventId = Uuid.random().toString()),
            ref.copy(originLedgerId = "cloud-main", targetGatewayId = "another gateway"),
            ref.copy(eventId = system.id.toString()),
            ref.asUnavailable(),
            ref,
        ).map { UIMessage.user("followup").copy(replyTo = it) }
        // The running request predates revocation of the last input's quote.
        val storedUsers = users.dropLast(1) + users.last().copy(replyTo = ref.asUnavailable())
        val conversation = Conversation.ofId(id).copy(messageNodes = (listOf(target, system) + storedUsers).map { MessageNode.of(it) })
        conversationRepository().insertConversation(conversation)
        val gateway = ScriptedGateway(listOf(ScriptedGateway.Attempt(listOf(completeChunk("ok")))))
        val model = visionModel()
        engine(gateway).generateRound(request(model, settings(model, providerSetting(model)), users, conversation,
            stream = false, firstTurnUserId = users.first().id)) {}
        val user = gateway.received.single().single { it.role == MessageRole.USER }
        assertEquals(listOf(users.joinToString("\n\n") { "followup" }), user.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
    }

    private suspend fun conversationFor(messages: List<UIMessage>): Conversation {
        val conversation = Conversation(
            id = Uuid.random(),
            assistantId = AMBER_AGENT_ID,
            messageNodes = messages.map { MessageNode.of(it) },
        )
        conversationRepository().insertConversation(conversation)
        return conversation
    }

    /** An image-carrying user turn — the vision fallback's precondition. */
    private fun imageUserMessage(): UIMessage = UIMessage(
        role = MessageRole.USER,
        parts = listOf(
            UIMessagePart.Text("这张图里是什么？"),
            // Plain URL (not a data: URI): the conversation row refuses to
            // persist base64 parts, and the vision fallback only needs a
            // non-blank image URL.
            UIMessagePart.Image(url = "https://example.com/cat.png"),
        ),
    )

    private fun deltaChunk(
        text: String?,
        finishReason: String?,
    ): MessageChunk = MessageChunk(
        id = "engine_test_chunk",
        model = "engine-test-model",
        choices = listOf(
            UIMessageChoice(
                index = 0,
                delta = if (text != null) {
                    UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))
                } else {
                    null
                },
                message = null,
                finishReason = finishReason,
            )
        ),
    )

    @Test
    fun `a truncation from a failed attempt does not leak into the adopted fallback attempt`() = runBlocking {
        val model = visionModel()
        val gateway = ScriptedGateway(
            listOf(
                // Attempt 1 (primary): reports `length`, then dies with an
                // image-decode failure → the vision fallback adopts attempt 2.
                ScriptedGateway.Attempt(
                    chunks = listOf(deltaChunk(text = "写到一半", finishReason = "length")),
                    errorAfterChunks = ImageEncodingException(
                        imageUrl = "https://example.com/cat.png",
                        cause = IllegalStateException("decode failed"),
                    ),
                ),
                // Attempt 2 (vision fallback): succeeds, no finish_reason.
                ScriptedGateway.Attempt(chunks = listOf(deltaChunk(text = "图里是一只猫。", finishReason = null))),
            ),
        )
        val settings = settings(model, providerSetting(model))
        val messages = listOf(imageUserMessage())
        val generationRequest = request(model, settings, messages)

        val outcome = engine(gateway).generateRound(generationRequest) { }

        assertTrue("the vision fallback must have run", gateway.received.size == 2)
        assertEquals(
            listOf(generationRequest.conversation!!.id.toString(), generationRequest.conversation!!.id.toString()),
            gateway.receivedParams.map { it.sessionId },
        )
        assertFalse(
            "the abandoned attempt's `length` must not truncate the adopted output",
            outcome.outputLimitReached,
        )
    }

    @Test
    fun `a truncation in the adopted attempt still reports outputLimitReached`() = runBlocking {
        val model = visionModel()
        val gateway = ScriptedGateway(
            listOf(
                // The only attempt completes normally with `length` — a real
                // truncation of the adopted output.
                ScriptedGateway.Attempt(chunks = listOf(deltaChunk(text = "写到一半", finishReason = "length"))),
            ),
        )
        val settings = settings(model, providerSetting(model))
        val messages = listOf(imageUserMessage())

        val outcome = engine(gateway).generateRound(request(model, settings, messages)) { }

        assertTrue(outcome.outputLimitReached)
    }

    @Test
    fun `a normal stop after a truncation within one attempt wins`() = runBlocking {
        val model = visionModel()
        val gateway = ScriptedGateway(
            listOf(
                ScriptedGateway.Attempt(
                    chunks = listOf(
                        deltaChunk(text = "写到一半", finishReason = "length"),
                        deltaChunk(text = null, finishReason = "stop"),
                    ),
                ),
            ),
        )
        val settings = settings(model, providerSetting(model))
        val messages = listOf(imageUserMessage())

        val outcome = engine(gateway).generateRound(request(model, settings, messages)) { }

        assertFalse(outcome.outputLimitReached)
    }

    @Test
    fun `conversation keeps one session across rounds and isolates another conversation`() = runBlocking {
        val model = visionModel()
        val gateway = ScriptedGateway(
            listOf(
                ScriptedGateway.Attempt(chunks = listOf(deltaChunk(text = "第一轮", finishReason = null))),
                ScriptedGateway.Attempt(chunks = listOf(deltaChunk(text = "第二轮", finishReason = null))),
                ScriptedGateway.Attempt(chunks = listOf(deltaChunk(text = "另一个会话", finishReason = null))),
            ),
        )
        val settings = settings(model, providerSetting(model))
        val firstConversation = conversationFor(listOf(UIMessage.user("同一会话")))
        val secondConversation = conversationFor(listOf(UIMessage.user("另一个会话")))
        val firstRound = request(
            model,
            settings,
            listOf(UIMessage.user("第一轮")),
            conversation = firstConversation,
        )
        val secondRound = request(
            model,
            settings,
            listOf(UIMessage.user("第二轮")),
            conversation = firstConversation,
        )
        val otherConversationRound = request(
            model,
            settings,
            listOf(UIMessage.user("另一个会话")),
            conversation = secondConversation,
        )
        val roundEngine = engine(gateway)

        roundEngine.generateRound(firstRound) { }
        roundEngine.generateRound(secondRound) { }
        roundEngine.generateRound(otherConversationRound) { }

        assertEquals(
            listOf(
                firstConversation.id.toString(),
                firstConversation.id.toString(),
                secondConversation.id.toString(),
            ),
            gateway.receivedParams.map { it.sessionId },
        )
        assertNotEquals(firstConversation.id.toString(), secondConversation.id.toString())
    }
    private class RecordingWriter(
        private val commitFailure: Throwable? = null,
    ) : AgentEventWriter {
        val snapshots = mutableListOf<ChatEventPayload.RequestSnapshot>()

        override fun emit(transient: AgentEventPayload.Transient) = Unit
        override suspend fun commit(final: AgentEventPayload.Final) {
            commitFailure?.let { throw it }
            snapshots += final as ChatEventPayload.RequestSnapshot
        }
        override suspend fun flush() = Unit
        override suspend fun commitError(throwable: Throwable, recoverable: Boolean) = Unit
    }

    private fun completeChunk(
        text: String,
        finishReason: String? = null,
        tokens: Int = 7,
    ) = MessageChunk(
        id = "complete_test_chunk",
        model = "engine-test-model",
        choices = listOf(
            UIMessageChoice(
                index = 0,
                message = UIMessage.assistant(text),
                delta = null,
                finishReason = finishReason,
            ),
        ),
        usage = TokenUsage(promptTokens = tokens, completionTokens = tokens + 1),
    )

    private val validWidget = """
        ```show-widget
        {"title":"Flow","widget_code":"<svg viewBox=\"0 0 680 240\"><text x=\"24\" y=\"40\">adopted repair</text></svg>"}
        ```
    """.trimIndent()

    private fun widgetSettings(model: Model, provider: ProviderSetting.OpenAI): Settings =
        settings(model, provider).let {
            it.copy(agentRuntime = it.agentRuntime.copy(generativeUi = GenerativeUiSetting(enabled = true)))
        }

    private fun List<UIMessage>.assistantText(): String =
        lastOrNull { it.role == MessageRole.ASSISTANT }?.parts
            ?.filterIsInstance<UIMessagePart.Text>()?.joinToString("\n") { it.text }.orEmpty()

    private fun assertWireMatchesSnapshot(
        writer: RecordingWriter,
        wireIndex: Int,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ) {
        assertEquals("snapshot commits before its wire call", wireIndex + 1, writer.snapshots.size)
        val snapshot = writer.snapshots.last()
        assertEquals(wireIndex, snapshot.attempt)
        assertEquals(3, snapshot.stepIndex)
        assertEquals(messages.size, snapshot.messageCount)
        assertEquals(
            sha256Hex(json.encodeToString(ListSerializer(UIMessage.serializer()), messages)),
            snapshot.messagesDigest,
        )
        assertEquals(sha256Hex(params.tools.map { it.name }.sorted().joinToString("\n")), snapshot.toolCatalogDigest)
        assertEquals(params.tools.size, snapshot.exposedToolCount)
    }

    @Test
    fun `reading a PPT discussion keeps the answer without a repair request`() = runBlocking {
        val answer = "群里这几条是在核对跑分，董思伽关心的是换机意愿。"
        for (stream in listOf(false, true)) {
            val gateway = ScriptedGateway(listOf(ScriptedGateway.Attempt(listOf(completeChunk(answer)))))
            val model = visionModel()
            val turn = request(
                model, widgetSettings(model, providerSetting(model)),
                listOf(UIMessage.user("宝宝，赵大哥进 Q3 PPT 讨论群看董思伽那几条")), stream = stream,
            )
            var finalMessages = emptyList<UIMessage>()
            engine(gateway).generateRound(turn) { finalMessages = it.messages }
            assertEquals(answer, finalMessages.assistantText())
            assertEquals(1, gateway.received.size)
            assertEquals(null, turn.processingStatus.value)
        }
    }

    @Test
    fun `failed document repair keeps readable prose from the adopted attempt`() = runBlocking {
        val incomplete = "```html-page\n<main><h1>简报</h1><p>未完成"
        val summary = "群里还在核对数据，周五前更新。"
        val repaired = "核对结果分三部分，优先确认换机意愿。"
        for (stream in listOf(false, true)) {
            for ((repair, expected) in listOf(incomplete to summary, "$repaired\n$incomplete" to repaired)) {
                val gateway = ScriptedGateway(listOf(
                    ScriptedGateway.Attempt(listOf(completeChunk(summary, "stop"))),
                    ScriptedGateway.Attempt(listOf(completeChunk(repair, "length"))),
                ))
                val model = visionModel()
                val turn = request(
                    model, widgetSettings(model, providerSetting(model)),
                    listOf(UIMessage.user("把群聊总结成网页")), stream = stream,
                )
                var finalMessages = emptyList<UIMessage>()
                val outcome = engine(gateway).generateRound(turn) { finalMessages = it.messages }
                assertEquals(2, gateway.received.size)
                assertTrue(gateway.received.last().any { "html-page" in it.toText() })
                assertEquals(expected, finalMessages.assistantText())
                assertEquals(expected == repaired, outcome.outputLimitReached)
            }
        }
    }

    @Test
    fun `an interrupted document repair preserves the first answer and its finish reason`() = runBlocking {
        val answer = "目前只收到了两组数据，第三组还在核对。"
        val model = visionModel()
        val gateway = ScriptedGateway(listOf(
            ScriptedGateway.Attempt(listOf(completeChunk(answer, "length"))),
            ScriptedGateway.Attempt(emptyList(), java.net.SocketException("connection reset")),
        ))
        val turn = request(
            model, widgetSettings(model, providerSetting(model)), listOf(UIMessage.user("做份 PPT")), stream = true,
        )
        var finalMessages = emptyList<UIMessage>()
        val outcome = engine(gateway).generateRound(turn) { finalMessages = it.messages }
        assertTrue(outcome.outputLimitReached)
        assertEquals(answer, finalMessages.assistantText())
        assertEquals(2, gateway.received.size)
    }

    @Test
    fun `two incomplete decks yield an honest notice without a synthetic artifact`() = runBlocking {
        val incomplete = "```html-deck\n<div id='deck'><section class='slide'>"
        val model = visionModel()
        val gateway = ScriptedGateway(List(2) { ScriptedGateway.Attempt(listOf(completeChunk(incomplete))) })
        val turn = request(
            model, widgetSettings(model, providerSetting(model)), listOf(UIMessage.user("做份 PPT")), stream = true,
        )
        var finalMessages = emptyList<UIMessage>()
        engine(gateway).generateRound(turn) { finalMessages = it.messages }
        val text = finalMessages.assistantText()
        assertEquals(GenerativeWidgetCopy.from(context).incompleteFullHtmlMessage, text)
        assertFalse("FULL HTML DECK" in text || "fallback live deck preview" in text)
    }

    @Test
    fun `complete repair adopts its own finish and usage with audited tool-free request`() = runBlocking {
        val model = visionModel()
        val provider = providerSetting(model)
        val writer = RecordingWriter()
        var wireIndex = 0
        val gateway = ScriptedGateway(
            attempts = listOf(
                ScriptedGateway.Attempt(listOf(completeChunk("discarded primary", "length", tokens = 101))),
                ScriptedGateway.Attempt(listOf(completeChunk(validWidget, tokens = 11))),
            ),
            beforeWire = { messages, params -> assertWireMatchesSnapshot(writer, wireIndex++, messages, params) },
        )
        val tool = Tool(name = "write_file", description = "side effect") { emptyList() }
        val generationRequest = request(
            model, widgetSettings(model, provider), listOf(UIMessage.user("画一个流程图")),
            stream = false, tools = listOf(tool), events = writer,
        )
        val updates = mutableListOf<GenerationUpdate>()

        val outcome = engine(gateway).generateRound(generationRequest) { updates += it }

        assertFalse(outcome.outputLimitReached)
        assertEquals(listOf("primary", "generative_ui_repair"), writer.snapshots.map { it.kind })
        assertEquals(listOf(1, 0), gateway.receivedParams.map { it.tools.size })
        assertEquals(List(2) { generationRequest.conversation!!.id.toString() }, gateway.receivedParams.map { it.sessionId })
        assertEquals(1, updates.size)
        assertEquals(validWidget, updates.single().messages.assistantText())
        assertEquals(TokenUsage(promptTokens = 11, completionTokens = 12, totalTokens = 23), updates.single().messages.last().usage)
        assertEquals(null, generationRequest.processingStatus.value)
    }

    @Test
    fun `complete length on the adopted repair still reports output limit`() = runBlocking {
        val model = visionModel()
        val gateway = ScriptedGateway(listOf(
            ScriptedGateway.Attempt(listOf(completeChunk("discarded primary", "stop"))),
            ScriptedGateway.Attempt(listOf(completeChunk(validWidget, "length"))),
        ))
        val generationRequest = request(
            model, widgetSettings(model, providerSetting(model)), listOf(UIMessage.user("画一个流程图")),
            stream = false,
        )
        var finalMessages = emptyList<UIMessage>()

        val outcome = engine(gateway).generateRound(generationRequest) { finalMessages = it.messages }

        assertTrue(outcome.outputLimitReached)
        assertEquals(validWidget, finalMessages.assistantText())
        assertEquals(2, gateway.received.size)
    }

    @Test
    fun linkedMediaGuidanceUsesOnlyLatestRequestWithoutTools() = runBlocking {
        val model = visionModel()
        val history = listOf(UIMessage.user("播放 https://example.org/clip.m4a"))
        val prefixes = mutableListOf<String>()
        for (messages in listOf(history, history + UIMessage.assistant("好") + UIMessage.user("早上好"))) {
            val gateway = ScriptedGateway(listOf(ScriptedGateway.Attempt(listOf(completeChunk("ok")))))
            engine(gateway).generateRound(request(model, settings(model, providerSetting(model)), messages, stream = false)) {}
            val system = gateway.received.single().filter { it.role == MessageRole.SYSTEM }.joinToString { it.toText() }
            assertEquals(messages.size == 1, system.contains("YouTube 视频"))
            val parts = gateway.received.single().filter { it.role == MessageRole.SYSTEM }
                .flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>()
            fun block(tag: String) = parts.singleOrNull {
                it.metadata?.get("system_prompt_block")?.jsonPrimitive?.content == tag
            }?.text.orEmpty()
            prefixes += block("static")
            assertTrue(prefixes.last().contains("视频直链"))
            assertFalse(prefixes.last().contains("YouTube 视频"))
            assertEquals(messages.size == 1, block("dynamic").contains("YouTube 视频"))
        }
        assertEquals(prefixes.first(), prefixes.last())
    }

    @Test
    fun `complete plain length without repair reports output limit`() = runBlocking {
        val model = visionModel()
        val gateway = ScriptedGateway(listOf(
            ScriptedGateway.Attempt(listOf(completeChunk("plain incomplete answer", "length"))),
        ))
        val outcome = engine(gateway).generateRound(request(
            model, settings(model, providerSetting(model)), listOf(UIMessage.user("ordinary question")), stream = false,
        )) { }
        assertTrue(outcome.outputLimitReached)
        assertEquals(1, gateway.received.size)
    }

    @Test
    fun `complete repair network failure resets outer retry and isolates accepted usage`() = runTest {
        val model = visionModel()
        val writer = RecordingWriter()
        var wireIndex = 0
        val gateway = ScriptedGateway(
            listOf(
                ScriptedGateway.Attempt(listOf(completeChunk("discarded primary", "length", tokens = 101))),
                ScriptedGateway.Attempt(emptyList(), java.net.SocketException("connection reset")),
                ScriptedGateway.Attempt(listOf(completeChunk(validWidget, tokens = 13))),
            ),
            beforeWire = { messages, params -> assertWireMatchesSnapshot(writer, wireIndex++, messages, params) },
        )
        val configured = widgetSettings(model, providerSetting(model)).let {
            it.copy(agentRuntime = it.agentRuntime.copy(generationRetry = GenerationRetrySetting(
                maxRetries = 1, initialDelayMs = 1_000L, jitterRatio = 0f,
            )))
        }
        val generationRequest = request(
            model, configured, listOf(UIMessage.user("画一个流程图")), stream = false,
            tools = listOf(Tool(name = "write_file", description = "side effect") { emptyList() }), events = writer,
        )
        val updates = mutableListOf<GenerationUpdate>()

        val outcome = engine(gateway).generateRound(generationRequest) { updates += it }

        assertFalse(outcome.outputLimitReached)
        assertEquals(listOf("primary", "generative_ui_repair", "primary"), writer.snapshots.map { it.kind })
        assertEquals(listOf(1, 0, 1), gateway.receivedParams.map { it.tools.size })
        assertEquals(gateway.received.first(), gateway.received.last())
        assertEquals(List(3) { generationRequest.conversation!!.id.toString() }, gateway.receivedParams.map { it.sessionId })
        assertEquals(2, updates.size)
        assertEquals(generationRequest.messages, updates.first().messages)
        assertEquals(validWidget, updates.last().messages.assistantText())
        assertEquals(TokenUsage(promptTokens = 13, completionTokens = 14, totalTokens = 27), updates.last().messages.last().usage)
        assertEquals(null, generationRequest.processingStatus.value)
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test
    fun `complete snapshot cancellation prevents wire and retry`() = runBlocking {
        val model = visionModel()
        val gateway = ScriptedGateway(emptyList())
        val generationRequest = request(
            model, settings(model, providerSetting(model)), listOf(UIMessage.user("question")), stream = false,
            events = RecordingWriter(CancellationException("stop during snapshot")),
        )
        val failure = runCatching { engine(gateway).generateRound(generationRequest) { error("no update") } }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals("stop during snapshot", failure?.message)
        assertTrue(gateway.received.isEmpty())
    }

    @Test
    fun `complete ordinary snapshot failure remains best effort`() = runBlocking {
        val model = visionModel()
        val gateway = ScriptedGateway(listOf(ScriptedGateway.Attempt(listOf(completeChunk("answer", "stop")))))
        val generationRequest = request(
            model, settings(model, providerSetting(model)), listOf(UIMessage.user("question")), stream = false,
            events = RecordingWriter(IllegalStateException("audit unavailable")),
        )
        val outcome = engine(gateway).generateRound(generationRequest) { }
        assertFalse(outcome.outputLimitReached)
        assertEquals(1, gateway.received.size)
    }

    @Test
    fun `complete vision fallback replaces image through actual OCR transformer`() = runBlocking {
        val model = visionModel()
        val ocrModel = visionModel().copy(id = Uuid.random(), modelId = "ocr-model")
        val provider = providerSetting(model).copy(models = listOf(model, ocrModel))
        val gateway = ScriptedGateway(listOf(
            ScriptedGateway.Attempt(emptyList(), ImageEncodingException("https://example.com/cat.png", IllegalStateException("decode failed"))),
            ScriptedGateway.Attempt(listOf(completeChunk("OCR recognized a tabby cat", "stop"))),
            ScriptedGateway.Attempt(listOf(completeChunk("adopted cat answer", "length"))),
        ))
        val catalog = providerCatalog(gateway)
        startKoin { modules(module {
            single<android.content.Context> { context }
            single { catalog }
        }) }
        try {
            val configured = settings(model, provider).copy(providers = listOf(provider), ocrModelId = ocrModel.id)
            val generationRequest = request(
                model, configured, listOf(imageUserMessage()), stream = false, transformers = listOf(OcrTransformer),
            )
            var finalMessages = emptyList<UIMessage>()

            val outcome = engine(gateway, catalog).generateRound(generationRequest) { finalMessages = it.messages }

            assertTrue(outcome.outputLimitReached)
            assertEquals(listOf(model.modelId, ocrModel.modelId, model.modelId), gateway.receivedParams.map { it.model.modelId })
            assertTrue(gateway.received.first().any { it.parts.any { part -> part is UIMessagePart.Image } })
            assertFalse(gateway.received.last().any { it.parts.any { part -> part is UIMessagePart.Image } })
            assertTrue(gateway.received.last().any { it.parts.any { part -> part is UIMessagePart.Text && "OCR recognized a tabby cat" in part.text } })
            assertEquals(gateway.receivedParams.first().sessionId, gateway.receivedParams.last().sessionId)
            assertEquals("adopted cat answer", finalMessages.assistantText())
            assertEquals(null, generationRequest.processingStatus.value)
        } finally {
            stopKoin()
        }
    }

    @Test
    fun `model group defaults and explicit overrides reach actual wire params`() = runBlocking {
        val model = visionModel().copy(modelId = "gpt-5.4")
        val groupSettings = settings(model, providerSetting(model)).copy(
            contextMessageSize = 0,
            modelGroupSessionDefaults = listOf(ModelGroupSessionDefault(
                groupId = "openai_reasoning",
                contextMessageSize = 2,
                maxTokens = 321,
            )),
        )
        val gateway = ScriptedGateway(listOf(
            ScriptedGateway.Attempt(listOf(completeChunk("group reply"))),
            ScriptedGateway.Attempt(listOf(completeChunk("explicit reply"))),
        ))
        val roundEngine = engine(gateway)
        val messages = listOf(UIMessage.user("Answer this question"))
        roundEngine.generateRound(request(model, groupSettings, messages, stream = false)) { }
        roundEngine.generateRound(request(model, groupSettings.copy(
            maxTokens = 654,
            reasoningLevel = ReasoningLevel.HIGH,
            temperature = 0.25f,
        ), messages, stream = false)) { }
        assertEquals(listOf(321, 654), gateway.receivedParams.map { it.maxTokens })
        assertEquals(listOf(ReasoningLevel.MEDIUM, ReasoningLevel.HIGH), gateway.receivedParams.map { it.reasoningLevel })
        assertEquals(0.25f, gateway.receivedParams.last().temperature)
    }

}
