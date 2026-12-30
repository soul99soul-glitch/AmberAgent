package app.amber.ai.provider.providers.openai

import app.amber.ai.provider.CustomBody
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import app.amber.ai.provider.ImageGenerationMode
import app.amber.ai.provider.ImageGenerationParams
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.providers.OpenAIProvider
import app.amber.ai.ui.ImageAspectRatio
import okhttp3.MultipartBody
import okio.Buffer
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import app.amber.ai.registry.ModelRegistry
import app.amber.ai.provider.ModelType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import kotlin.uuid.Uuid

/**
 * P6-02 — request construction for create vs edit (plan §P6-02 #5/#7):
 * - create keeps the historic `/images/generations` JSON body (no mode /
 *   source fields leak in);
 * - edit builds the `/images/edits` multipart with the source image file +
 *   prompt + model + n + size, and rejects missing / deleted / oversized /
 *   unsupported-format sources before any upload.
 */
class OpenAIImageEditRequestTest {

    private val provider = OpenAIProvider(okhttp3.OkHttpClient(), null)

    private fun setting() = ProviderSetting.OpenAI(
        id = Uuid.random(),
        baseUrl = "https://api.openai.com/v1",
        useResponseApi = true,
        authMode = app.amber.ai.provider.OpenAIAuthMode.API_KEY,
        name = "OpenAI",
    )

    private fun params(
        prompt: String = "add a hat",
        mode: ImageGenerationMode = ImageGenerationMode.EDIT,
        sourceImageUrl: String? = null,
    ) = ImageGenerationParams(
        model = Model(modelId = "gpt-image-1", displayName = "GPT Image"),
        prompt = prompt,
        numOfImages = 1,
        aspectRatio = ImageAspectRatio.LANDSCAPE,
        mode = mode,
        sourceImageUrl = sourceImageUrl,
    )

    @Test
    fun createBodyIsUnchangedJsonWithoutModeOrSourceFields() {
        val body = provider.buildImagesGenerationsBody(params(mode = ImageGenerationMode.CREATE))
        assertTrue(body.contains("\"model\":\"gpt-image-1\""))
        assertTrue(body.contains("\"prompt\":\"add a hat\""))
        assertTrue(body.contains("\"n\":1"))
        assertTrue(body.contains("\"size\":\"1536x1024\""))
        // P6-02 regression guard: edit fields never leak into create requests.
        assertFalse(body.contains("\"mode\""))
        assertFalse(body.contains("source_image_url"))
    }

    @Test
    fun openAIAndCodexOnlyUsePresetsForEveryRatioAndResolution() {
        for (ratio in ImageAspectRatio.entries) for (resolution in listOf(null, "1K", "2K", "4K")) {
            val input = params(mode = ImageGenerationMode.CREATE).copy(aspectRatio = ratio, resolution = resolution)
            val (w, h) = ratio.ratio.split(':').map(String::toInt)
            val preset = when {
                w > h -> "1536x1024"
                h > w -> "1024x1536"
                else -> "1024x1024"
            }
            assertEquals(preset, OpenAIProvider.imageSizeString(input))
            assertTrue(provider.buildImagesGenerationsBody(input).contains("\"size\":\"$preset\""))
        }
    }

    @Test
    fun customDimensionsUseOrientationPresetUnlessBailian() {
        val body = provider.buildImagesGenerationsBody(
            params(mode = ImageGenerationMode.CREATE)
                .copy(customWidth = 512, customHeight = 768)
        )
        assertTrue(body.contains("\"size\":\"1024x1536\""))
        val input = params(mode = ImageGenerationMode.CREATE).copy(customWidth = 512, customHeight = 768)
        assertEquals("512x768", OpenAIProvider.imageSizeString(input, bailian = true))
        val override = input.copy(customBody = listOf(CustomBody("size", kotlinx.serialization.json.JsonPrimitive("4096x4096"))))
        assertTrue(provider.buildImagesGenerationsBody(override).contains("\"size\":\"1024x1536\""))
    }

    @Test
    fun customSizeFallsBackToPresetMappingWhenOnlyOneDimensionProvided() {
        val body = provider.buildImagesGenerationsBody(
            params(mode = ImageGenerationMode.CREATE)
                .copy(customWidth = 512)
        )
        // Custom size needs BOTH dimensions; partial input falls back to the
        // aspect-ratio preset (LANDSCAPE here).
        assertTrue(body.contains("\"size\":\"1536x1024\""))
    }

    @Test
    fun editMultipartCarriesSourceFilePromptModelSizeAndCount() {
        val source = File.createTempFile("source", ".png").apply {
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4))
            deleteOnExit()
        }
        val body = provider.buildImagesEditMultipart(
            params(sourceImageUrl = "file://${source.absolutePath}")
        )
        assertEquals(MultipartBody.FORM, body.type)

        val parts = body.parts.associate { part ->
            val name = part.headers
                ?.get("Content-Disposition")
                ?.substringAfter("name=\"", "")
                ?.substringBefore("\"")
                ?: ""
            name to part.body
        }
        assertEquals("gpt-image-1", readUtf8(parts.getValue("model")))
        assertEquals("add a hat", readUtf8(parts.getValue("prompt")))
        assertEquals("1", readUtf8(parts.getValue("n")))
        assertEquals("1536x1024", readUtf8(parts.getValue("size")))
        // The uploaded bytes are exactly the source file contents.
        val imageBytes = readBytes(parts.getValue("image"))
        assertEquals(
            "137,80,78,71,1,2,3,4",
            imageBytes.joinToString(",") { b -> (b.toInt() and 0xFF).toString() },
        )
    }

    @Test
    fun editMultipartUsesPresetForCustomDimensions() {
        val source = File.createTempFile("source", ".png").apply {
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4))
            deleteOnExit()
        }
        val body = provider.buildImagesEditMultipart(
            params(sourceImageUrl = "file://${source.absolutePath}")
                .copy(customWidth = 512, customHeight = 768)
        )
        val parts = body.parts.associate { part ->
            val name = part.headers
                ?.get("Content-Disposition")
                ?.substringAfter("name=\"", "")
                ?.substringBefore("\"")
                ?: ""
            name to part.body
        }
        assertEquals("1024x1536", readUtf8(parts.getValue("size")))
    }

    @Test
    fun editWithoutSourceUrlFails() {
        try {
            provider.buildImagesEditMultipart(params(sourceImageUrl = null))
            fail("expected failure for missing source URL")
        } catch (e: Exception) {
            assertTrue(e.message.orEmpty().contains("source image URL"))
        }
    }

    @Test
    fun editWithDeletedSourceFails() {
        val gone = File.createTempFile("gone", ".png")
        gone.delete()
        try {
            provider.buildImagesEditMultipart(params(sourceImageUrl = "file://${gone.absolutePath}"))
            fail("expected failure for deleted source")
        } catch (e: Exception) {
            assertTrue(e.message.orEmpty().contains("not found"))
        }
    }

    @Test
    fun editWithOversizedSourceFails() {
        val big = File.createTempFile("big", ".png").apply {
            writeBytes(ByteArray(OpenAIProvider.IMAGE_EDIT_MAX_SOURCE_BYTES.toInt() + 1))
            deleteOnExit()
        }
        try {
            provider.buildImagesEditMultipart(params(sourceImageUrl = "file://${big.absolutePath}"))
            fail("expected failure for oversized source")
        } catch (e: Exception) {
            assertTrue(e.message.orEmpty().contains("limit"))
        }
    }

    @Test
    fun editWithUnsupportedFormatFails() {
        val gif = File.createTempFile("anim", ".gif").apply {
            writeBytes(byteArrayOf(0x47, 0x49, 0x46, 1, 2, 3))
            deleteOnExit()
        }
        try {
            provider.buildImagesEditMultipart(params(sourceImageUrl = "file://${gif.absolutePath}"))
            fail("expected failure for unsupported format")
        } catch (e: Exception) {
            assertTrue(e.message.orEmpty().contains("format"))
        }
    }

    @Test
    fun qwenImageCatalogAndRegistration() {
        for (id in listOf(
            "qwen-image-3.5", "Qwen-Image-3.0-pro", "qwen-image-3.0", "qwen-image-2.1-pro",
            "qwen-image-2.1-turbo", "vendor/qwen-image-2.0", "qwen-image",
        )) {
            val type = ModelRegistry.registrationType(id)
            assertEquals(ModelType.IMAGE, type)
            assertTrue(ModelRegistry.registrationAbilities(id, type, setting()).isEmpty())
        }
        assertEquals(ModelType.CHAT, ModelRegistry.registrationType("qwen3.5-plus"))
        assertEquals(ModelType.EMBEDDING, ModelRegistry.registrationType("other", ModelType.EMBEDDING))
    }

    @Test
    fun qwenLegacyHostsExplainWorkspaceBeforeUpload() = runBlocking {
        val api = OpenAIProvider(okhttp3.OkHttpClient.Builder().addInterceptor {
            throw java.io.IOException("unexpected upload")
        }.build(), null)
        for (host in listOf("dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com")) {
            val target = setting().copy(apiKey = "test", baseUrl = "https://$host/compatible-mode/v1")
            for (mode in listOf(ImageGenerationMode.CREATE, ImageGenerationMode.EDIT)) {
                val input = params(mode = mode, sourceImageUrl = "https://example.org/a.png")
                    .copy(model = Model(modelId = "qwen-image-3.5"))
                val message = runCatching { api.generateImage(target, input) }.exceptionOrNull()?.message.orEmpty()
                assertTrue(message, message.contains("Base URL") && message.contains("业务空间"))
                assertTrue(message, message.contains(".maas.aliyuncs.com/compatible-mode/v1"))
            }
        }
    }

    @Test
    fun bailianEditRejectsMissingImagesAndCapsLocalFilesAtTenMB() {
        fun body(source: String?) = provider.buildImagesGenerationsBody(params(sourceImageUrl = source), bailian = true)
        for (source in listOf(null, "", "  ")) assertTrue(runCatching { body(source) }.isFailure)
        val file = File.createTempFile("reference", ".png").apply { deleteOnExit() }
        val url = "file://$file"
        assertTrue(runCatching { body(url) }.isFailure)
        java.io.RandomAccessFile(file, "rw").use { it.setLength(10L * 1024 * 1024) }
        assertTrue(body(url).contains("data:image/png;base64,"))
        file.appendBytes(byteArrayOf(0))
        assertTrue(runCatching { body(url) }.exceptionOrNull()?.message.orEmpty().contains("10MB"))
    }

    @Test
    fun bailianReferenceCannotBeOverwrittenWithNullOrEmptyArray() {
        val url = "https://example.org/reference.png"
        for (invalid in listOf(JsonNull, JsonArray(emptyList()))) {
            val input = params(sourceImageUrl = url).copy(customBody = listOf(CustomBody("image", invalid)))
            assertTrue(provider.buildImagesGenerationsBody(input, bailian = true).contains("\"image\":\"$url\""))
            val create = input.copy(mode = ImageGenerationMode.CREATE)
            assertFalse(provider.buildImagesGenerationsBody(create, bailian = true).contains("\"image\":"))
        }
    }

    @Test
    fun routesEditRequestsWithoutMultipartFallback() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body("""{"data":[{"b64_json":"AQID"}]}""".toResponseBody()).build()
        }.build()
        val api = OpenAIProvider(client, null)
        val source = File.createTempFile("reference", ".webp").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
        val input = params(sourceImageUrl = "file://$source")
        val other = setting().copy(apiKey = "test", baseUrl = "https://aliyuncs.com.example/v1")
        api.generateImage(other, input.copy(model = Model(modelId = "qwen-image-3.5")))
        assertEquals("/v1/images/generations", requests.single().url.encodedPath)
        val body = readUtf8(requests.single().body!!)
        assertTrue(body.contains("data:image/webp;base64,AQID"))
        assertTrue(body.contains("\"size\":\"1536x864\""))
        assertTrue(body.contains("\"response_format\":\"b64_json\""))
        val bailian = other.copy(baseUrl = "https://ws.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/")
        val remote = "https://example.org/art.png?signature=a%2Bb"
        api.generateImage(bailian, input.copy(sourceImageUrl = remote))
        assertEquals("/compatible-mode/v1/images/generations", requests.last().url.encodedPath)
        assertTrue(readUtf8(requests.last().body!!).contains("\"image\":\"$remote\""))
        api.generateImage(other.copy(baseUrl = other.baseUrl + "/"), input.copy(resolution = "4K"))
        assertEquals("/v1/images/edits", requests.last().url.encodedPath)
        assertTrue(requests.last().body is MultipartBody)
        assertTrue("1536x1024" in readUtf8(requests.last().body!!))
        api.generateImage(bailian, input.copy(mode = ImageGenerationMode.CREATE, numOfImages = 2))
        assertEquals(5, requests.size)
        for (request in requests.takeLast(2)) {
            assertTrue(readUtf8(request.body!!).contains("\"n\":1"))
            assertFalse(readUtf8(request.body!!).contains("\"image\":"))
        }
    }

    private fun readUtf8(body: okhttp3.RequestBody): String = readBytes(body).decodeToString()

    private fun readBytes(body: okhttp3.RequestBody): ByteArray {
        val buffer = Buffer()
        body.writeTo(buffer)
        return buffer.readByteArray()
    }
}
