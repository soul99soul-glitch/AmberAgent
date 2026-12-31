package app.amber.core.repository

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import app.amber.agent.data.db.AppDatabase
import app.amber.ai.core.InputSchema
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.provider.ImageReference
import app.amber.core.ai.tools.imageReferences
import app.amber.core.ai.tools.resolveImageModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import app.amber.ai.core.Tool
import app.amber.ai.provider.ImageGenerationMode
import app.amber.ai.provider.ImageGenerationParams
import app.amber.ai.provider.Model
import app.amber.ai.provider.ModelType
import app.amber.ai.provider.ImageModelGateway
import app.amber.ai.provider.TextModelGateway
import app.amber.ai.provider.ProviderCatalog
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.ui.ImageAspectRatio
import app.amber.ai.ui.ImageGenerationItem
import app.amber.ai.ui.ImageGenerationResult
import app.amber.ai.ui.MessageChunk
import app.amber.ai.ui.UIMessage
import app.amber.agent.data.files.CasTestFixtures
import app.amber.core.ai.tools.createImageGenTool
import app.amber.core.files.FilesManager
import app.amber.core.infra.AppScope
import app.amber.core.settings.Settings
import app.amber.core.settings.prefs.SettingsAggregator
import app.amber.feature.prompts.AgentPromptConfigRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.uuid.Uuid

/**
 * P6-02 — edit loop validation (plan §P6-02 #7, JVM-executable part):
 * - create path unchanged (params stay CREATE / no source);
 * - edit request construction carries the source reference;
 * - deleted source fails with a distinguishable error;
 * - unsupported provider fails honestly (no fake support);
 * - oversized / unsupported-format / out-of-conversation sources are
 *   rejected before any provider call;
 * - the generate_image tool schema exposes edit params only when the
 *   provider declares edit capability, and mode=edit routes to the
 *   repository with the resolved source.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImageGenerationRepositoryTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var settingsStore: SettingsAggregator
    private lateinit var filesManager: FilesManager
    private lateinit var providerCatalog: ProviderCatalog
    private lateinit var fakeProvider: FakeImageProvider
    private lateinit var repository: ImageGenerationRepository
    private lateinit var imageModel: Model

    @Before
    fun setUp() = runTest {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val appScope = AppScope()
        filesManager = FilesManager(context, FilesRepository(db.managedFileDao()), appScope)
        val testRoot = File(context.cacheDir, "img-gen-${System.nanoTime()}").apply { mkdirs() }
        settingsStore = CasTestFixtures.settingsAggregator(context, testRoot)

        imageModel = Model(
            modelId = "gpt-image-test",
            displayName = "GPT Image Test",
            type = ModelType.IMAGE,
        )
        val openAiSetting = ProviderSetting.OpenAI(apiKey = "test", models = listOf(imageModel))
        settingsStore.update(
            Settings(
                providers = listOf(openAiSetting),
                imageGenerationModelId = imageModel.id,
            )
        )

        fakeProvider = FakeImageProvider()
        val httpClient = okhttp3.OkHttpClient()
        providerCatalog = ProviderCatalog(
            openAIProvider = app.amber.ai.provider.providers.OpenAIProvider(httpClient, context),
            googleProvider = app.amber.ai.provider.providers.GoogleProvider(httpClient, context),
            claudeProvider = app.amber.ai.provider.providers.ClaudeProvider(httpClient, context),
            openAITextGateway = fakeProvider,
            openAIImageGateway = fakeProvider,
        )

        repository = ImageGenerationRepository(
            settingsStore = settingsStore,
            providerCatalog = providerCatalog,
            filesManager = filesManager,
            promptConfigRepository = AgentPromptConfigRepository(context),
            context = context,
            workspaceManager = app.amber.feature.workspace.WorkspaceManager(context),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun conversationId(): Uuid = Uuid.random()

    // ---- repository: create ----

    @Test
    fun createPassesCreateParamsAndWritesFiles() = runTest {
        val result = repository.generateForConversation(
            modelId = imageModel.id,
            prompt = "a cat",
            aspectRatio = ImageAspectRatio.SQUARE,
            numOfImages = 1,
            conversationId = conversationId(),
        )
        assertTrue(result.isSuccess)
        val received = fakeProvider.received.single()
        assertEquals(ImageGenerationMode.CREATE, received.mode)
        assertNull(received.sourceImageUrl)
        val saved = result.getOrThrow().single()
        assertTrue(saved.file.exists())
    }

    @Test
    fun partialWriteFailureRemovesFilesCreatedByThisInvocation() = runTest {
        val conversationId = conversationId()
        fakeProvider.generatedItems = listOf(
            fakeProvider.generatedItems.single(),
            ImageGenerationItem(data = "%%%invalid%%%", mimeType = "image/png"),
        )

        val result = repository.generateForConversation(
            modelId = imageModel.id,
            prompt = "two cats",
            aspectRatio = ImageAspectRatio.SQUARE,
            numOfImages = 2,
            conversationId = conversationId,
        )

        assertTrue(result.isFailure)
        assertTrue(filesManager.getChatImagesDir(conversationId).listFiles().orEmpty().isEmpty())
    }

    @Test
    fun emptyProviderResultFailsInsteadOfReportingSuccess() = runTest {
        val conversationId = conversationId()
        fakeProvider.generatedItems = emptyList()

        val result = repository.generateForConversation(
            modelId = imageModel.id,
            prompt = "an empty result",
            aspectRatio = ImageAspectRatio.SQUARE,
            numOfImages = 1,
            conversationId = conversationId,
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("no images"))
        assertTrue(filesManager.getChatImagesDir(conversationId).listFiles().orEmpty().isEmpty())
    }

    // ---- repository: edit ----

    @Test
    fun editPassesEditParamsWithSourceReference() = runTest {
        val conversationId = conversationId()
        val source = File(filesManager.getChatMediaDir(conversationId), "source image.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4))
        }
        val result = repository.generateForConversation(
            modelId = imageModel.id,
            prompt = "make it night",
            aspectRatio = ImageAspectRatio.LANDSCAPE,
            numOfImages = 1,
            conversationId = conversationId,
            mode = ImageGenerationMode.EDIT,
            sourceImageUrl = Uri.fromFile(source).toString(),
        )
        assertTrue(result.isSuccess)
        val received = fakeProvider.received.single()
        assertEquals(ImageGenerationMode.EDIT, received.mode)
        assertEquals("file://${source.canonicalPath}", received.sourceImageUrl)
        assertTrue(result.getOrThrow().single().file.exists())
    }

    @Test
    fun editWithDeletedSourceFails() = runTest {
        val conversationId = conversationId()
        val gone = File(filesManager.getChatImagesDir(conversationId), "gone.png")
        gone.parentFile?.mkdirs()
        gone.writeBytes(byteArrayOf(1, 2, 3))
        gone.delete()
        val result = repository.generateForConversation(
            modelId = imageModel.id,
            prompt = "make it night",
            aspectRatio = ImageAspectRatio.SQUARE,
            numOfImages = 1,
            conversationId = conversationId,
            mode = ImageGenerationMode.EDIT,
            sourceImageUrl = "file://${gone.absolutePath}",
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message.orEmpty().contains("not found"))
        assertTrue(fakeProvider.received.isEmpty())
    }

    @Test
    fun editWithoutSourceUrlFails() = runTest {
        val result = repository.generateForConversation(
            modelId = imageModel.id,
            prompt = "make it night",
            aspectRatio = ImageAspectRatio.SQUARE,
            numOfImages = 1,
            conversationId = conversationId(),
            mode = ImageGenerationMode.EDIT,
            sourceImageUrl = null,
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message.orEmpty().contains("source image URL"))
    }

    @Test
    fun editWithUnsupportedProviderFailsHonestly() = runTest {
        fakeProvider.editSupported = false
        val conversationId = conversationId()
        val source = File(filesManager.getChatImagesDir(conversationId), "source.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4))
        }
        val result = repository.generateForConversation(
            modelId = imageModel.id,
            prompt = "make it night",
            aspectRatio = ImageAspectRatio.SQUARE,
            numOfImages = 1,
            conversationId = conversationId,
            mode = ImageGenerationMode.EDIT,
            sourceImageUrl = "file://${source.absolutePath}",
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message.orEmpty().contains("does not support editing"))
        assertTrue(fakeProvider.received.isEmpty())
    }

    @Test
    fun bailianBlocksInsecureOrPrivateReferenceBeforeProvider() = runTest {
        val qwen = imageModel.copy(modelId = "qwen-image-3.5")
        settingsStore.update(Settings(providers = listOf(ProviderSetting.OpenAI(models = listOf(qwen))),
            imageGenerationModelId = qwen.id))
        for (url in listOf("http://8.8.8.8/a", "https://127.0.0.1/a", "https://169.254.169.254/a",
            "https://192.168.1.2/a", "https://[::1]/a", "https://user:pass@8.8.8.8/a")) {
            val result = repository.generateForConversation(
                qwen.id, "edit", ImageAspectRatio.SQUARE, 1, conversationId(), ImageGenerationMode.EDIT, url,
            )
            assertTrue(url, result.isFailure)
        }
        assertTrue(fakeProvider.received.isEmpty())
    }

    @Test
    fun openAIReceiptReflectsEffectivePixelsInsteadOfRequested4K() = runTest {
        val output = createImageGenTool(conversationId(), settingsStore, repository).execute(
            Json.parseToJsonElement("""{"prompt":"test","resolution":"4K","aspect_ratio":"16:9"}"""),
        )
        val receipt = Json.parseToJsonElement(output.filterIsInstance<UIMessagePart.Text>().single().text).jsonObject
        // The test provider actually returns a one-pixel PNG.
        assertEquals("1x1", receipt.getValue("actual_size").jsonPrimitive.content)
        assertEquals("1x1", receipt.getValue("actual_resolution").jsonPrimitive.content)
    }

    @Test
    fun qwenEditAcceptsTenMBOnlyUpToTheLimit() = runTest {
        val qwen = imageModel.copy(modelId = "qwen-image-3.5")
        settingsStore.update(Settings(providers = listOf(ProviderSetting.OpenAI(models = listOf(qwen))),
            imageGenerationModelId = qwen.id))
        val conversation = conversationId()
        val source = File(filesManager.getChatImagesDir(conversation), "reference.png")
        source.parentFile?.mkdirs()
        java.io.RandomAccessFile(source, "rw").use { it.setLength(10L * 1024 * 1024) }
        suspend fun edit() = repository.generateForConversation(
            qwen.id, "edit", ImageAspectRatio.SQUARE, 1, conversation, ImageGenerationMode.EDIT, "file://$source",
        )
        edit().getOrThrow()
        source.appendBytes(byteArrayOf(0))
        assertTrue(edit().exceptionOrNull()?.message.orEmpty().contains("10MB"))
        assertEquals(1, fakeProvider.received.size)
    }

    @Test
    fun editWithOversizedSourceFails() = runTest {
        val conversationId = conversationId()
        val source = File(filesManager.getChatImagesDir(conversationId), "big.png").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray((5 * 1024 * 1024) + 1))
        }
        val result = repository.generateForConversation(
            modelId = imageModel.id,
            prompt = "make it night",
            aspectRatio = ImageAspectRatio.SQUARE,
            numOfImages = 1,
            conversationId = conversationId,
            mode = ImageGenerationMode.EDIT,
            sourceImageUrl = "file://${source.absolutePath}",
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message.orEmpty().contains("too large"))
        assertTrue(fakeProvider.received.isEmpty())
    }

    @Test
    fun editWithUnsupportedFormatFails() = runTest {
        val conversationId = conversationId()
        val source = File(filesManager.getChatImagesDir(conversationId), "anim.gif").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x47, 0x49, 0x46, 1, 2, 3))
        }
        val result = repository.generateForConversation(
            modelId = imageModel.id,
            prompt = "make it night",
            aspectRatio = ImageAspectRatio.SQUARE,
            numOfImages = 1,
            conversationId = conversationId,
            mode = ImageGenerationMode.EDIT,
            sourceImageUrl = "file://${source.absolutePath}",
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message.orEmpty().contains("format"))
        assertTrue(fakeProvider.received.isEmpty())
    }

    @Test
    fun editWithSourceOutsideConversationFails() = runTest {
        // A valid png placed outside the conversation's chat_images dir must
        // be rejected (controlled reference — no arbitrary file reads).
        val outside = File(context.cacheDir, "outside.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val result = repository.generateForConversation(
            modelId = imageModel.id,
            prompt = "make it night",
            aspectRatio = ImageAspectRatio.SQUARE,
            numOfImages = 1,
            conversationId = conversationId(),
            mode = ImageGenerationMode.EDIT,
            sourceImageUrl = "file://${outside.absolutePath}",
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message.orEmpty().contains("outside"))
        assertTrue(fakeProvider.received.isEmpty())
    }

    // ---- tool: schema + execute wiring ----

    @Test
    fun toolSchemaExposesEditParamsOnlyWhenCapable() = runTest {
        val conversationId = conversationId()
        fakeProvider.editSupported = true
        val capableTool = createImageGenTool(conversationId, settingsStore, repository)
        val capableProperties = (capableTool.parameters() as InputSchema.Obj).properties
        assertTrue(capableProperties.containsKey("mode"))
        assertTrue(capableProperties.containsKey("source_image_url"))
        assertEquals(listOf("prompt"), (capableTool.parameters() as InputSchema.Obj).required)

        fakeProvider.editSupported = false
        val createOnlyTool = createImageGenTool(conversationId, settingsStore, repository)
        val createOnlyProperties = (createOnlyTool.parameters() as InputSchema.Obj).properties
        assertFalse(createOnlyProperties.containsKey("mode"))
        assertFalse(createOnlyProperties.containsKey("source_image_url"))
        assertEquals(listOf("prompt"), (createOnlyTool.parameters() as InputSchema.Obj).required)
    }

    @Test
    fun toolCreateArgsStayCreate() = runTest {
        val tool = createImageGenTool(conversationId(), settingsStore, repository)
        val parts = tool.execute(
            buildJsonObject {
                put("prompt", "a dog")
                put("aspect_ratio", "1:1")
                put("count", 1)
            }
        )
        assertTrue(parts.isNotEmpty())
        assertEquals(ImageGenerationMode.CREATE, fakeProvider.received.single().mode)
        assertNull(fakeProvider.received.single().sourceImageUrl)
    }

    @Test
    fun toolEditArgsResolveSourceFromResolver() = runTest {
        val conversationId = conversationId()
        val source = File(filesManager.getChatImagesDir(conversationId), "source.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4))
        }
        val tool = createImageGenTool(
            conversationId = conversationId,
            settingsStore = settingsStore,
            imageGenerationRepository = repository,
            sourceImageResolver = { "file://${source.absolutePath}" },
        )
        val parts = tool.execute(
            buildJsonObject {
                put("prompt", "make it night")
                put("mode", "edit")
            }
        )
        assertTrue(parts.isNotEmpty())
        val received = fakeProvider.received.single()
        assertEquals(ImageGenerationMode.EDIT, received.mode)
        assertEquals("file://${source.canonicalPath}", received.sourceImageUrl)
        // The result image parts record the source reference.
        val imageParts = parts.filterIsInstance<app.amber.ai.ui.UIMessagePart.Image>()
        assertEquals(1, imageParts.size)
        val modeMeta = imageParts.single().metadata?.get("mode") as? kotlinx.serialization.json.JsonPrimitive
        assertEquals("EDIT", modeMeta?.contentOrNull)
        assertTrue(imageParts.single().metadata.toString().contains("edit_source_url"))
    }

    @Test
    fun v2ReferencesMergeAliasesAndRejectBase64() = runTest {
        val attached = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image("file:///a.png"), UIMessagePart.Image("file:///b.png")))
        val result = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Tool("t", "generate_image", "{}", output = listOf(UIMessagePart.Image("file:///generated.png")))))
        suspend fun resolve(raw: String) = imageReferences(Json.parseToJsonElement(raw).jsonObject, { listOf(attached, result) }, { null })
        val refs = resolve("""{"reference_images":["all_attached",{"url":"latest_generated","role":"subject"},{"source":"persona","description":"style"}],"source_image_url":"file:///other.jpg"}""")
        assertEquals(listOf("file:///a.png","file:///b.png","file:///generated.png","persona","file:///other.jpg"), refs.map { it.source })
        assertEquals("subject", refs[2].label)
        assertEquals("style", refs[3].label)
        assertEquals("file:///b.png", resolve("""{"reference_images":["latest","attached"]}""").single().source)
        assertTrue(runCatching { resolve("""{"reference_images":["data:image/png;base64,AQID"]}""") }.isFailure)
    }

    @Test
    fun v2SingleCallModelAndReceiptDoNotChangeDefaults() = runTest {
        val qwen = Model(modelId = "qwen-image-3.5", type = ModelType.IMAGE)
        val banana = Model(modelId = "gemini-nano-banana-2.1", type = ModelType.IMAGE)
        val providers = listOf(
            ProviderSetting.OpenAI(apiKey = "fixture", models = listOf(imageModel, qwen)),
            ProviderSetting.Google(apiKey = "fixture", models = listOf(banana)),
            ProviderSetting.Google(enabled = false, apiKey = "fixture", models = listOf(banana.copy(id = Uuid.random(), modelId = "disabled"))),
            ProviderSetting.OpenAI(apiKey = "", models = listOf(qwen.copy(id = Uuid.random(), modelId = "no-key"))),
        )
        val config = Settings(providers = providers, imageGenerationModelId = imageModel.id)
        assertEquals(banana.id, config.resolveImageModel("Nano Banana 2.1").id)
        assertEquals(qwen.id, config.resolveImageModel("Qwen Image 3.5").id)
        for (name in listOf("disabled", "no-key", "unknown")) {
            val error = runCatching { config.resolveImageModel(name) }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("qwen-image-3.5"))
            assertFalse(error?.message.orEmpty().contains(name))
        }
        settingsStore.update(config)
        val id = conversationId()
        val tool = createImageGenTool(id, settingsStore, repository)
        val properties = (tool.parameters() as InputSchema.Obj).properties
        assertTrue(properties.keys.containsAll(listOf("reference_images", "resolution", "model")))
        val output = tool.execute(Json.parseToJsonElement("""{"prompt":"paint","model":"qwen-image-3.5","resolution":"4K","aspect_ratio":"4:3","reference_images":[{"source":"https://8.8.8.8/a.png","label":"人物"},"https://8.8.8.8/b.png"]}"""))
        val params = fakeProvider.received.single()
        assertEquals(ImageGenerationMode.EDIT, params.mode)
        assertEquals(2, params.references.size)
        assertEquals("人物", params.references.first().label)
        assertEquals("2K", params.resolution)
        assertEquals(imageModel.id, settingsStore.settingsFlow.value.imageGenerationModelId)
        val receipt = Json.parseToJsonElement(output.filterIsInstance<UIMessagePart.Text>().single().text).jsonObject
        assertEquals("ok", receipt.getValue("status").jsonPrimitive.content)
        assertEquals("1", receipt.getValue("count").jsonPrimitive.content)
        assertEquals("EDIT", receipt.getValue("mode").jsonPrimitive.content)
        assertEquals("https://8.8.8.8/a.png", receipt.getValue("edit_source_url").jsonPrimitive.content)
        assertEquals("qwen-image-3.5", receipt.getValue("actual_model").jsonPrimitive.content)
        assertEquals("2K", receipt.getValue("actual_resolution").jsonPrimitive.content)
        assertTrue(receipt.getValue("actual_size").jsonPrimitive.content.contains("x"))
        assertEquals(output.filterIsInstance<UIMessagePart.Image>().single().url, receipt.getValue("image_uris").jsonArray.single().jsonPrimitive.content)
        val hint = receipt.getValue("edit_hint").jsonPrimitive.content
        assertTrue(hint.contains("""{"reference_images":["latest_generated"]}"""))
        assertTrue(hint.contains("本批最后一张生成图"))
        assertTrue(hint.contains("image_uris") && hint.contains("URI"))
        assertTrue(hint.contains("latest 指用户附图") && hint.contains("勿依赖默认附件"))
    }

    @Test
    fun v2PersonaRequiresExplicitOptInAndCleansTemporaryFiles() = runTest {
        val config = AgentPromptConfigRepository(context)
        val previous = config.readImageConfig()
        val repo = ImageGenerationRepository(settingsStore, providerCatalog, filesManager, config, context,
            app.amber.feature.workspace.WorkspaceManager(context),
            personaImage = { java.util.Base64.getDecoder().decode(fakeProvider.generatedItems.single().data) })
        suspend fun draw() = repo.generateForConversation(imageModel.id, "portrait", ImageAspectRatio.SQUARE, 1,
            conversationId(), referenceImages = listOf(ImageReference("persona")))
        try {
            config.writeImageConfig(previous.copy(personaReference = false))
            assertTrue(draw().isFailure)
            assertTrue(fakeProvider.received.isEmpty())
            config.writeImageConfig(previous.copy(personaReference = true))
            draw().getOrThrow()
            assertFalse(File(fakeProvider.received.single().references.single().source.removePrefix("file://")).exists())
        } finally {
            config.writeImageConfig(previous)
        }
    }

    /** Fake image provider recording every received params object. */
    private class FakeImageProvider(
        var editSupported: Boolean = true,
    ) : TextModelGateway<ProviderSetting.OpenAI>, ImageModelGateway<ProviderSetting.OpenAI> {
        val received = mutableListOf<ImageGenerationParams>()
        var generatedItems: List<ImageGenerationItem> = listOf(
            ImageGenerationItem(
                data = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==",
                mimeType = "image/png",
            )
        )

        override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> = emptyList()

        override suspend fun complete(
            providerSetting: ProviderSetting.OpenAI,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): MessageChunk = error("not used")

        override suspend fun stream(
            providerSetting: ProviderSetting.OpenAI,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<MessageChunk> = error("not used")

        override suspend fun generateImage(
            providerSetting: ProviderSetting.OpenAI,
            params: ImageGenerationParams,
        ): ImageGenerationResult {
            received += params
            return ImageGenerationResult(items = generatedItems)
        }

        override fun supportsImageEdit(providerSetting: ProviderSetting.OpenAI): Boolean = editSupported
    }
}
