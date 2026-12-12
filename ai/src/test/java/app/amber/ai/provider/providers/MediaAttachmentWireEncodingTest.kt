package app.amber.ai.provider.providers

import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Modality
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.TextGenerationParams
import app.amber.ai.provider.providers.openai.ChatCompletionsAPI
import app.amber.ai.provider.providers.openai.ResponseRequestEncoder
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.MAX_INLINE_MEDIA_BYTES
import app.amber.ai.util.MEDIA_METADATA_FILE_NAME
import app.amber.ai.util.MediaEncodingException
import app.amber.ai.util.encodeBase64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.util.Base64

class MediaAttachmentWireEncodingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createTempMediaFile(name: String, bytes: ByteArray): String {
        val file = tempFolder.newFile(name)
        file.writeBytes(bytes)
        return file.toURI().toString()
    }

    private fun invokeBuildChatCompletionRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
    ): JsonObject {
        val api = ChatCompletionsAPI(OkHttpClient())
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        return method.invoke(api, messages, params, providerSetting, false) as JsonObject
    }

    @Test
    fun `file encoder streams video and audio and enforces 15 MB hard limit`() {
        val sampleBytes = byteArrayOf(1, 2, 3, 4, 5, 6)
        val expectedBase64 = Base64.getEncoder().encodeToString(sampleBytes)

        val videoUrl = createTempMediaFile("clip.mov", sampleBytes)
        val video = UIMessagePart.Video(url = videoUrl, mime = "video/quicktime")
        assertEquals(expectedBase64, video.encodeBase64(withPrefix = false).getOrThrow())
        assertEquals("data:video/quicktime;base64,$expectedBase64", video.encodeBase64(withPrefix = true).getOrThrow())

        val audioUrl = createTempMediaFile("voice.m4a", sampleBytes)
        val audio = UIMessagePart.Audio(url = audioUrl, fileName = "voice.m4a", mime = "audio/m4a")
        assertEquals(expectedBase64, audio.encodeBase64(withPrefix = false).getOrThrow())
        assertEquals("data:audio/m4a;base64,$expectedBase64", audio.encodeBase64(withPrefix = true).getOrThrow())

        val oversized = tempFolder.newFile("huge.mp4")
        RandomAccessFile(oversized, "rw").use { it.setLength(MAX_INLINE_MEDIA_BYTES + 1L) }
        val oversizedResult = UIMessagePart.Video(url = oversized.toURI().toString(), mime = "video/mp4")
            .encodeBase64(withPrefix = false)
        assertTrue(oversizedResult.isFailure)
        assertTrue(oversizedResult.exceptionOrNull() is MediaEncodingException)
        assertTrue(oversizedResult.exceptionOrNull()?.message?.contains("15 MB") == true)
    }

    @Test
    fun `gemini adapter encodes video and audio inlineData and throws on encoding failure`() {
        val adapter = GeminiGenerateContentAdapter()
        val videoBytes = "video-bytes".toByteArray()
        val audioBytes = "audio-bytes".toByteArray()
        val videoPart = UIMessagePart.Video(
            url = createTempMediaFile("demo.mp4", videoBytes),
            mime = "video/mp4",
        )
        val audioPart = UIMessagePart.Audio(
            url = createTempMediaFile("note.wav", audioBytes),
            fileName = "note.wav",
            mime = "audio/wav",
        )

        val contents = adapter.encodeContents(
            listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text("Check media"), videoPart, audioPart),
                )
            )
        )
        val parts = contents.single().jsonObject.getValue("parts").jsonArray
        assertEquals(3, parts.size)
        val videoInline = parts[1].jsonObject.getValue("inlineData").jsonObject
        assertEquals("video/mp4", videoInline["mimeType"]?.jsonPrimitive?.content)
        assertEquals(Base64.getEncoder().encodeToString(videoBytes), videoInline["data"]?.jsonPrimitive?.content)

        val audioInline = parts[2].jsonObject.getValue("inlineData").jsonObject
        assertEquals("audio/wav", audioInline["mimeType"]?.jsonPrimitive?.content)
        assertEquals(Base64.getEncoder().encodeToString(audioBytes), audioInline["data"]?.jsonPrimitive?.content)

        try {
            adapter.encodeContents(
                listOf(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(UIMessagePart.Video("file:///nonexistent/missing.mp4", mime = "video/mp4")),
                    )
                )
            )
            fail("Expected MediaEncodingException for missing video file")
        } catch (_: MediaEncodingException) {
            // Expected: must throw instead of silently dropping via getOrNull().
        }
    }

    @Test
    fun `openai official chat completions supports wav and mp3 input_audio and degrades video and m4a`() {
        val mp3Bytes = "fake-mp3".toByteArray()
        val m4aBytes = "fake-m4a".toByteArray()
        val mp4Bytes = "fake-mp4".toByteArray()
        val officialProvider = ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1")
        val model = Model(
            modelId = "gpt-4o-audio-preview",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE, Modality.AUDIO, Modality.VIDEO),
        )
        val request = invokeBuildChatCompletionRequest(
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Text("Listen"),
                        UIMessagePart.Audio(createTempMediaFile("clip.mp3", mp3Bytes), fileName = "clip.mp3", mime = "audio/mpeg"),
                        UIMessagePart.Audio(createTempMediaFile("memo.m4a", m4aBytes), fileName = "memo.m4a", mime = "audio/m4a"),
                        UIMessagePart.Video(
                            url = createTempMediaFile("movie.mp4", mp4Bytes),
                            mime = "video/mp4",
                            metadata = buildJsonObject { put(MEDIA_METADATA_FILE_NAME, "movie.mp4") },
                        ),
                    ),
                )
            ),
            params = TextGenerationParams(model = model),
            providerSetting = officialProvider,
        )

        val content = request.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
        assertEquals(4, content.size)
        val mp3Part = content[1].jsonObject
        assertEquals("input_audio", mp3Part["type"]?.jsonPrimitive?.content)
        val inputAudio = mp3Part.getValue("input_audio").jsonObject
        assertEquals("mp3", inputAudio["format"]?.jsonPrimitive?.content)
        val rawData = inputAudio["data"]?.jsonPrimitive?.content.orEmpty()
        assertFalse(rawData.startsWith("data:"))
        assertEquals(Base64.getEncoder().encodeToString(mp3Bytes), rawData)

        // Official OpenAI degrades non-wav/mp3 audio and video to historical text placeholder.
        assertEquals("text", content[2].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("[历史音频附件: memo.m4a]", content[2].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals("text", content[3].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("[历史视频附件: movie.mp4]", content[3].jsonObject["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun `third party openai gateway encodes m4a input_audio and video_url only when model declares video`() {
        val m4aBytes = "gateway-m4a".toByteArray()
        val mp4Bytes = "gateway-mp4".toByteArray()
        val gatewayProvider = ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1")
        val fullModel = Model(
            modelId = "google/gemini-2.5-flash",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE, Modality.AUDIO, Modality.VIDEO),
        )
        val videoUrl = createTempMediaFile("clip.mp4", mp4Bytes)
        val audioUrl = createTempMediaFile("voice.m4a", m4aBytes)

        val request = invokeBuildChatCompletionRequest(
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Text("Analyze"),
                        UIMessagePart.Audio(audioUrl, fileName = "voice.m4a", mime = "audio/m4a"),
                        UIMessagePart.Video(videoUrl, mime = "video/mp4"),
                    ),
                )
            ),
            params = TextGenerationParams(model = fullModel),
            providerSetting = gatewayProvider,
        )

        val content = request.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
        assertEquals(3, content.size)
        val audioObj = content[1].jsonObject
        assertEquals("input_audio", audioObj["type"]?.jsonPrimitive?.content)
        assertEquals("m4a", audioObj.getValue("input_audio").jsonObject["format"]?.jsonPrimitive?.content)
        assertEquals(
            Base64.getEncoder().encodeToString(m4aBytes),
            audioObj.getValue("input_audio").jsonObject["data"]?.jsonPrimitive?.content,
        )

        val videoObj = content[2].jsonObject
        assertEquals("video_url", videoObj["type"]?.jsonPrimitive?.content)
        assertEquals(
            "data:video/mp4;base64,${Base64.getEncoder().encodeToString(mp4Bytes)}",
            videoObj.getValue("video_url").jsonObject["url"]?.jsonPrimitive?.content,
        )

        // When model does NOT declare VIDEO, gateway request degrades video to text placeholder.
        val audioOnlyModel = fullModel.copy(inputModalities = listOf(Modality.TEXT, Modality.AUDIO))
        val degradedReq = invokeBuildChatCompletionRequest(
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Video(
                            url = videoUrl,
                            mime = "video/mp4",
                            metadata = buildJsonObject { put(MEDIA_METADATA_FILE_NAME, "clip.mp4") },
                        ),
                    ),
                )
            ),
            params = TextGenerationParams(model = audioOnlyModel),
            providerSetting = gatewayProvider,
        )
        val degradedContent = degradedReq.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
        assertEquals("text", degradedContent.single().jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("[历史视频附件: clip.mp4]", degradedContent.single().jsonObject["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun `responses api and anthropic degrade historical video and audio to text placeholders`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("Earlier turn"),
                    UIMessagePart.Video(
                        url = "file:///tmp/demo.mp4",
                        mime = "video/mp4",
                        metadata = buildJsonObject { put(MEDIA_METADATA_FILE_NAME, "demo.mp4") },
                    ),
                    UIMessagePart.Audio(
                        url = "file:///tmp/rec.m4a",
                        fileName = "rec.m4a",
                        mime = "audio/m4a",
                    ),
                ),
            )
        )

        val responsesItems = ResponseRequestEncoder.buildMessages(messages)
        val responsesContent = responsesItems.single().jsonObject.getValue("content").jsonArray
        assertEquals(3, responsesContent.size)
        assertEquals("input_text", responsesContent[1].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("[历史视频附件: demo.mp4]", responsesContent[1].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals("input_text", responsesContent[2].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("[历史音频附件: rec.m4a]", responsesContent[2].jsonObject["text"]?.jsonPrimitive?.content)

        val claudeTurns = AnthropicMessagesAdapter().encodeConversation(messages, promptCaching = false)
        val claudeContent = claudeTurns.single().jsonObject.getValue("content").jsonArray
        assertEquals(3, claudeContent.size)
        assertEquals("text", claudeContent[1].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("[历史视频附件: demo.mp4]", claudeContent[1].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals("text", claudeContent[2].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("[历史音频附件: rec.m4a]", claudeContent[2].jsonObject["text"]?.jsonPrimitive?.content)
    }
}
