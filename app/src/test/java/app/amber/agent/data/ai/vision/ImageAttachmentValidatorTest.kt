package app.amber.core.ai.vision

import app.amber.ai.provider.Modality
import app.amber.ai.provider.Model
import app.amber.ai.provider.OpenAIAuthMode
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.MAX_CLOUD_RELAY_MEDIA_BYTES
import app.amber.ai.util.MAX_INLINE_MEDIA_BYTES
import app.amber.core.settings.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class ImageAttachmentValidatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun tempFileUrl(name: String, sizeBytes: Long = 16L): String {
        val file = tempFolder.newFile(name)
        RandomAccessFile(file, "rw").use { it.setLength(sizeBytes) }
        return file.toURI().toString()
    }

    private fun settingsWith(provider: ProviderSetting, model: Model): Settings {
        val updatedProvider = provider.addModel(model)
        return Settings(
            providers = listOf(updatedProvider),
            chatModelId = model.id,
        )
    }

    @Test
    fun `unsupported image url should block send`() {
        val status = ImageAttachmentValidator.inspectImage(
            image = UIMessagePart.Image("content://missing-image"),
            settings = Settings(),
        )

        assertEquals(ImageAttachmentStatusKind.BLOCKED, status.kind)
        assertTrue(status.message.contains("image source is not supported"))
    }

    @Test
    fun `more than four images should block send before encoding`() {
        val status = ImageAttachmentValidator.firstBlockingIssue(
            parts = List(5) { UIMessagePart.Image("content://missing-image-$it") },
            settings = Settings(),
        )

        assertEquals(ImageAttachmentStatusKind.BLOCKED, status?.kind)
        assertTrue(status?.message?.contains("At most 4 images") == true)
    }

    @Test
    fun `layer A blocks video and audio when model input modalities omit them`() {
        val model = Model(
            modelId = "gemini-2.5-flash",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        )
        val settings = settingsWith(ProviderSetting.Google(), model)
        val video = UIMessagePart.Video(tempFileUrl("clip.mp4"), mime = "video/mp4")
        val audio = UIMessagePart.Audio(tempFileUrl("note.mp3"), fileName = "note.mp3", mime = "audio/mpeg")

        val videoStatus = ImageAttachmentValidator.inspectVideo(video, settings)
        assertEquals(ImageAttachmentStatusKind.BLOCKED, videoStatus.kind)
        assertTrue(videoStatus.message.contains("video input", ignoreCase = true))

        val audioStatus = ImageAttachmentValidator.inspectAudio(audio, settings)
        assertEquals(ImageAttachmentStatusKind.BLOCKED, audioStatus.kind)
        assertTrue(audioStatus.message.contains("audio input", ignoreCase = true))
    }

    @Test
    fun `layer B enforces protocol support for google, claude, responses, official openai, and third party gateway`() {
        val fullModel = Model(
            modelId = "multi-model",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE, Modality.AUDIO, Modality.VIDEO),
        )
        val video = UIMessagePart.Video(tempFileUrl("clip.mp4"), mime = "video/mp4")
        val mp3Audio = UIMessagePart.Audio(tempFileUrl("ok.mp3"), fileName = "ok.mp3", mime = "audio/mpeg")
        val m4aAudio = UIMessagePart.Audio(tempFileUrl("memo.m4a"), fileName = "memo.m4a", mime = "audio/m4a")

        // Google supports both video and m4a audio natively.
        val googleSettings = settingsWith(ProviderSetting.Google(), fullModel)
        assertNull(ImageAttachmentValidator.firstBlockingIssue(listOf(video, m4aAudio), googleSettings))

        // Claude blocks both even when model flags are checked.
        val claudeSettings = settingsWith(ProviderSetting.Claude(), fullModel)
        assertEquals(
            ImageAttachmentStatusKind.BLOCKED,
            ImageAttachmentValidator.inspectVideo(video, claudeSettings).kind,
        )
        assertEquals(
            ImageAttachmentStatusKind.BLOCKED,
            ImageAttachmentValidator.inspectAudio(mp3Audio, claudeSettings).kind,
        )

        // OpenAI Responses API blocks both.
        val responsesSettings = settingsWith(
            ProviderSetting.OpenAI(useResponseApi = true),
            fullModel,
        )
        assertEquals(
            ImageAttachmentStatusKind.BLOCKED,
            ImageAttachmentValidator.inspectAudio(mp3Audio, responsesSettings).kind,
        )

        // Codex OAuth / SIWC also routes through Responses API and blocks audio.
        val codexSettings = settingsWith(
            ProviderSetting.OpenAI(authMode = OpenAIAuthMode.CODEX_OAUTH),
            fullModel,
        )
        assertEquals(
            ImageAttachmentStatusKind.BLOCKED,
            ImageAttachmentValidator.inspectAudio(mp3Audio, codexSettings).kind,
        )

        // Official OpenAI Chat Completions allows mp3/wav, blocks m4a and video.
        val officialOpenAI = settingsWith(
            ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1", useResponseApi = false),
            fullModel,
        )
        assertEquals(ImageAttachmentStatusKind.READY, ImageAttachmentValidator.inspectAudio(mp3Audio, officialOpenAI).kind)
        assertEquals(ImageAttachmentStatusKind.BLOCKED, ImageAttachmentValidator.inspectAudio(m4aAudio, officialOpenAI).kind)
        assertEquals(ImageAttachmentStatusKind.BLOCKED, ImageAttachmentValidator.inspectVideo(video, officialOpenAI).kind)

        // Third-party OpenAI-compatible gateway allows m4a and video when declared.
        val openRouter = settingsWith(
            ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", useResponseApi = false),
            fullModel,
        )
        assertNull(ImageAttachmentValidator.firstBlockingIssue(listOf(video, m4aAudio), openRouter))
    }

    @Test
    fun `mixed attachments use strict AND conjunction and enforce local 15 MB and cloud 8 MB limits`() {
        val fullModel = Model(
            modelId = "gemini-2.5-flash",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE, Modality.AUDIO, Modality.VIDEO),
        )
        val googleSettings = settingsWith(ProviderSetting.Google(), fullModel)

        // Combined 9 MB + 7 MB = 16 MB > 15 MB local total cap.
        val v9 = UIMessagePart.Video(tempFileUrl("v9.mp4", 9L * 1024L * 1024L), mime = "video/mp4")
        val a7 = UIMessagePart.Audio(tempFileUrl("a7.mp3", 7L * 1024L * 1024L), fileName = "a7.mp3", mime = "audio/mpeg")
        val totalBlocked = ImageAttachmentValidator.firstBlockingIssue(listOf(v9, a7), googleSettings)
        assertEquals(ImageAttachmentStatusKind.BLOCKED, totalBlocked?.kind)
        assertTrue(totalBlocked?.message?.contains("15 MB") == true)

        // Single > 15 MB local file blocked.
        val v16 = UIMessagePart.Video(tempFileUrl("v16.mp4", MAX_INLINE_MEDIA_BYTES + 1024L), mime = "video/mp4")
        val singleLocalBlocked = ImageAttachmentValidator.inspectVideo(v16, googleSettings)
        assertEquals(ImageAttachmentStatusKind.BLOCKED, singleLocalBlocked.kind)
        assertTrue(singleLocalBlocked.message.contains("15 MB"))

        // Cloud/Mac target enforces 8 MB per item and does not require a local chatModel.
        val v9CloudBlocked = ImageAttachmentValidator.firstBlockingIssue(
            parts = listOf(v9),
            settings = Settings(),
            isCloudOrMacTarget = true,
        )
        assertEquals(ImageAttachmentStatusKind.BLOCKED, v9CloudBlocked?.kind)
        assertTrue(v9CloudBlocked?.message?.contains("8 MB") == true)

        val v7 = UIMessagePart.Video(tempFileUrl("v7.mp4", MAX_CLOUD_RELAY_MEDIA_BYTES - 1024L), mime = "video/mp4")
        assertNull(
            ImageAttachmentValidator.firstBlockingIssue(
                parts = listOf(v7),
                settings = Settings(),
                isCloudOrMacTarget = true,
            )
        )
    }
}
