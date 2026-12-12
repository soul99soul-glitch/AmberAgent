package app.amber.core.ai

import app.amber.ai.core.MessageRole
import app.amber.ai.provider.Modality
import app.amber.ai.provider.Model
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.util.MEDIA_METADATA_DURATION_SECONDS
import app.amber.ai.util.MEDIA_METADATA_FILE_NAME
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OutboundMediaPreparationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun existingMediaUrl(name: String): String {
        val file = tempFolder.newFile(name)
        file.writeBytes(byteArrayOf(1, 2, 3))
        return file.toURI().toString()
    }

    @Test
    fun `inline media without names never puts base64 into either historical placeholder`() {
        val payload = "QUJD".repeat(4096)
        fun media() = UIMessage(role = MessageRole.USER, parts = listOf(
            UIMessagePart.Audio(url = "data:audio/mp4;base64,$payload", fileName = "", mime = "audio/mp4"),
            UIMessagePart.Video(url = "data:video/mp4;base64,$payload", mime = "video/mp4"),
        ))
        val latest = UIMessage.user("follow up")
        val result = prepareOutboundMediaMessages(
            messages = listOf(media(), UIMessage.assistant("one"), media(), UIMessage.assistant("two"), latest),
            model = Model(inputModalities = listOf(Modality.TEXT)),
            provider = ProviderSetting.Claude(),
            currentUserId = latest.id,
            compressionApplied = false,
        )
        val labels = listOf(result[0], result[2]).flatMap { it.parts }.map { (it as UIMessagePart.Text).text }
        assertTrue(labels.all { it.length < 32 })
        assertEquals(listOf("[早期音频附件: audio]", "[早期视频附件: video]", "[历史音频附件: audio]", "[历史视频附件: video]"), labels)
    }

    @Test
    fun `degrades incompatible historical media on model switch and missing local files`() {
        val videoUrl = existingMediaUrl("recent.mp4")
        val audioUrl = existingMediaUrl("recent.m4a")
        val recentTurn = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("Check this"),
                UIMessagePart.Video(
                    url = videoUrl,
                    mime = "video/mp4",
                    metadata = buildJsonObject {
                        put(MEDIA_METADATA_FILE_NAME, "recent.mp4")
                        put(MEDIA_METADATA_DURATION_SECONDS, 12.0)
                    },
                ),
                UIMessagePart.Audio(
                    url = audioUrl,
                    fileName = "recent.m4a",
                    mime = "audio/m4a",
                ),
            ),
        )
        val latestTurn = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("Follow up"),
                UIMessagePart.Video(
                    url = "file:///nonexistent/deleted.mp4",
                    mime = "video/mp4",
                    metadata = buildJsonObject { put(MEDIA_METADATA_FILE_NAME, "deleted.mp4") },
                ),
            ),
        )
        val claudeModel = Model(
            modelId = "claude-sonnet-4-6",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        )
        val prepared = prepareOutboundMediaMessages(
            messages = listOf(recentTurn, UIMessage.assistant("sure"), latestTurn),
            model = claudeModel,
            provider = ProviderSetting.Claude(),
            currentUserId = latestTurn.id,
            compressionApplied = false,
        )

        val outRecent = prepared[0]
        assertTrue(outRecent.parts.none { it is UIMessagePart.Video || it is UIMessagePart.Audio })
        assertEquals(
            listOf("Check this", "[历史视频附件: recent.mp4]", "[历史音频附件: recent.m4a]"),
            outRecent.parts.filterIsInstance<UIMessagePart.Text>().map { it.text },
        )

        val outLatest = prepared[2]
        assertTrue(outLatest.parts.none { it is UIMessagePart.Video })
        assertEquals(
            listOf("Follow up", "[历史视频附件: deleted.mp4]"),
            outLatest.parts.filterIsInstance<UIMessagePart.Text>().map { it.text },
        )
    }

    @Test
    fun `degrades recent previous turn media when compressionApplied is true`() {
        val videoUrl = existingMediaUrl("prev.mp4")
        val prevTurn = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Video(
                    url = videoUrl,
                    mime = "video/mp4",
                    metadata = buildJsonObject {
                        put(MEDIA_METADATA_FILE_NAME, "prev.mp4")
                        put(MEDIA_METADATA_DURATION_SECONDS, 25.0)
                    },
                ),
            ),
        )
        val currentTurn = UIMessage.user("Next question")
        val geminiModel = Model(
            modelId = "gemini-2.5-flash",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE, Modality.AUDIO, Modality.VIDEO),
        )

        val keptWhenUncompressed = prepareOutboundMediaMessages(
            messages = listOf(prevTurn, UIMessage.assistant("ok"), currentTurn),
            model = geminiModel,
            provider = ProviderSetting.Google(),
            currentUserId = currentTurn.id,
            compressionApplied = false,
        )
        assertTrue(keptWhenUncompressed[0].parts.single() is UIMessagePart.Video)

        val degradedWhenCompressed = prepareOutboundMediaMessages(
            messages = listOf(prevTurn, UIMessage.assistant("ok"), currentTurn),
            model = geminiModel,
            provider = ProviderSetting.Google(),
            currentUserId = currentTurn.id,
            compressionApplied = true,
        )
        assertEquals(
            "[早期视频附件: prev.mp4, 0:25]",
            (degradedWhenCompressed[0].parts.single() as UIMessagePart.Text).text,
        )
    }
}
