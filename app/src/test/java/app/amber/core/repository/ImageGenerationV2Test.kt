package app.amber.core.repository

import android.app.Application
import app.amber.ai.provider.*
import app.amber.ai.provider.providers.GoogleProvider
import app.amber.ai.provider.providers.OpenAIProvider
import app.amber.ai.registry.ModelRegistry
import app.amber.ai.ui.ImageAspectRatio
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImageGenerationV2Test {
    private val a = ImageReference("https://images.test/a.png", "人物")
    private val b = ImageReference("https://images.test/b.png", "背景")
    private val requests = mutableListOf<Pair<String, JsonObject>>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        if (request.method == "GET") {
            assertNull(request.header("x-goog-api-key"))
            response.header("Content-Type", "image/png").body(request.url.encodedPath.toResponseBody("image/png".toMediaType())).build()
        } else {
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            requests.add(request.url.encodedPath to Json.parseToJsonElement(body).jsonObject)
            val result = if (request.url.encodedPath.endsWith(":generateContent")) {
                """{"candidates":[{"content":{"role":"model","parts":[{"inlineData":{"mimeType":"image/png","data":"AQID"}}]}}]}"""
            } else """{"data":[{"b64_json":"AQID"}]}"""
            response.body(result.toResponseBody()).build()
        }
    }.build()
    private fun params(id: String) = ImageGenerationParams(
        model = Model(modelId = id, type = ModelRegistry.registrationType(id)),
        prompt = "paint", mode = ImageGenerationMode.EDIT, referenceImages = listOf(a, b),
        aspectRatio = ImageAspectRatio.ULTRAWIDE, resolution = "4K",
    )

    @Test
    fun googleNativeReferencesAreInterleavedAndDefaultResolutionIsOmitted() = runBlocking {
        val google = GoogleProvider(client)
        val setting = ProviderSetting.Google(apiKey = "test")
        for (id in listOf("gemini-nano-banana-3", "gemini-nano-banana-2.1", "gemini-3.1-flash-image-preview")) {
            val input = params(id)
            assertEquals(ModelType.IMAGE, input.model.type)
            assertTrue(google.supportsImageEdit(setting, input.model))
            assertEquals("AQID", google.generateImage(setting, input).items.single().data)
            val (path, body) = requests.last()
            assertTrue(path.endsWith("/$id:generateContent"))
            val config = body.getValue("generationConfig").jsonObject.getValue("imageConfig").jsonObject
            assertEquals("4K", config.getValue("imageSize").jsonPrimitive.content)
            assertEquals("21:9", config.getValue("aspectRatio").jsonPrimitive.content)
            val parts = body.getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray
            assertEquals("人物", parts[1].jsonObject.getValue("text").jsonPrimitive.content)
            assertEquals("背景", parts[3].jsonObject.getValue("text").jsonPrimitive.content)
            assertNotEquals(parts[2].jsonObject["inlineData"], parts[4].jsonObject["inlineData"])
        }
        val input = params("gemini-nano-banana-3")
        google.generateImage(setting, input.copy(resolution = null, referenceImages = List(14) { a }))
        assertFalse("imageSize" in requests.last().second.toString())
        assertTrue(runCatching { google.generateImage(setting, input.copy(referenceImages = List(15) { a })) }.isFailure)
        assertFalse(google.supportsImageEdit(setting, Model(modelId = "imagen-3")))
        assertEquals(ModelType.CHAT, ModelRegistry.registrationType("gemini-3.1-pro"))
    }

    @Test
    fun bailianMultipleAndSingleReferencesKeepOrderAndEnforceModelLimits() = runBlocking {
        val api = OpenAIProvider(client, null)
        val setting = ProviderSetting.OpenAI(baseUrl = "https://ws.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", apiKey = "fixture")
        val input = params("qwen-image-3.5")
        api.generateImage(setting, input)
        val (path, body) = requests.single()
        assertEquals("/compatible-mode/v1/images/generations", path)
        assertEquals(listOf(a.source, b.source), body.getValue("image").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("[参考图1: 人物]\n[参考图2: 背景]\npaint", body.getValue("prompt").jsonPrimitive.content)
        assertEquals("2037x873", body.getValue("size").jsonPrimitive.content)
        api.generateImage(setting, input.copy(referenceImages = listOf(a)))
        assertEquals(a.source, requests.last().second.getValue("image").jsonPrimitive.content)
        for ((id, limit) in listOf("3.0-pro" to 3, "3.5" to 10, "2.1-turbo" to 10)) {
            val valid = params("qwen-image-$id").copy(referenceImages = List(limit) { a })
            api.generateImage(setting, valid)
            assertTrue(runCatching { api.generateImage(setting, valid.copy(referenceImages = valid.references + b)) }.isFailure)
        }
        val old = setting.copy(baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1")
        assertTrue(runCatching { api.generateImage(old, input) }.exceptionOrNull()?.message.orEmpty().contains("业务空间"))
        assertEquals(5, requests.size)
    }

    @Test
    fun ratiosStayInBailianPixelBudget() {
        assertEquals(10, ImageAspectRatio.entries.size)
        assertEquals(ImageAspectRatio.PORTRAIT, ImageAspectRatio.parse("portrait"))
        for (ratio in ImageAspectRatio.entries) for (size in listOf("1K", "2K", "4K")) {
            val input = params("qwen-image-3.5").copy(aspectRatio = ratio, resolution = size)
            val (w, h) = OpenAIProvider.imageSizeString(input, true).split('x').map(String::toInt)
            val (rw, rh) = ratio.ratio.split(':').map(String::toInt)
            assertEquals(w * rh, h * rw)
            assertTrue(w * h in (512 * 512)..(2048 * 2048))
            assertTrue(maxOf(w, h) <= 2048)
        }
    }
}
