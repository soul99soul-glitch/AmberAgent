package app.amber.feature.ui.pages.chat

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 预取只负责"值得提前下载的图片 URL"。
 *
 * 规则：Image part 与正文 markdown 图都要，`data:` 内联图不重复入队（消息体里已经有了），
 * 视频/音频不在这里预取（视频封面只对本地文件取帧，没有网络请求）。
 */
class TimelineImagePrefetchTest {

    private fun node(vararg parts: UIMessagePart) = MessageNode(
        messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())),
    )

    @Test
    fun collectsPlainTextBodiesForMarkdownWarmup() {
        val bodies = node(
            UIMessagePart.Text("第一段 **重点**"),
            UIMessagePart.Image("https://example.com/a.png"),
            UIMessagePart.Text("第二段"),
        ).prefetchMarkdownBodies()
        assertEquals(listOf("第一段 **重点**", "第二段"), bodies)
    }

    @Test
    fun collectsImagePartsAndMarkdownImagesInOrder() {
        val urls = node(
            UIMessagePart.Image("https://example.com/a.png"),
            UIMessagePart.Text("看图 ![说明](https://example.com/b.jpg) 完"),
            UIMessagePart.Image("https://example.com/c.webp"),
        ).prefetchImageUrls()

        assertEquals(
            listOf(
                "https://example.com/a.png",
                "https://example.com/b.jpg",
                "https://example.com/c.webp",
            ),
            urls,
        )
    }

    @Test
    fun prefetchesOnlyTheSelectedMessageVariant() {
        val first = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Image("https://example.com/first.png")),
        )
        val selected = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Image("https://example.com/selected.png"),
                UIMessagePart.Text("![selected](https://example.com/selected-inline.png)"),
            ),
        )
        val last = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("![hidden](https://example.com/last.png)")),
        )
        val variants = MessageNode(messages = listOf(first, selected, last), selectIndex = 1)

        assertEquals(
            listOf("https://example.com/selected.png", "https://example.com/selected-inline.png"),
            variants.prefetchImageUrls(),
        )
        assertEquals(
            listOf("https://example.com/first.png"),
            variants.copy(selectIndex = 0).prefetchImageUrls(),
        )
    }

    @Test
    fun skipsInlineDataUrls() {
        val urls = node(
            UIMessagePart.Image("data:image/png;base64,AAAA"),
            UIMessagePart.Image("https://example.com/real.png"),
        ).prefetchImageUrls()

        assertEquals(listOf("https://example.com/real.png"), urls)
    }

    @Test
    fun skipsVideoAndAudio() {
        val urls = node(
            UIMessagePart.Video(url = "file:///v/clip.mp4"),
            UIMessagePart.Audio(url = "file:///a/voice.m4a"),
        ).prefetchImageUrls()

        assertEquals(emptyList<String>(), urls)
    }

    @Test
    fun ignoresMarkdownImageSyntaxInsideCodeFence() {
        val urls = node(
            UIMessagePart.Text("```\n![x](https://example.com/code.png)\n```"),
        ).prefetchImageUrls()

        assertEquals(emptyList<String>(), urls)
    }

    @Test
    fun overlappingSlicesPrefetchOnceAndAnEditedMessageSuppliesItsNewUrls() {
        val first = node(UIMessagePart.Image("file:///first.png"))
        val second = node(UIMessagePart.Image("file:///second.png"))
        val plan = ChatTimelinePlan(
            entries = emptyList(),
            lazyItemMessageIndexes = listOf(1, 1, 1, 0),
            lazyIndexByMessageIndex = mapOf(1 to 0, 0 to 3),
            postSendState = PostSendTimelineState(null, null, null, null, false),
            timelineLoading = false,
        )
        val window = TimelineImagePrefetchWindow()
        assertEquals(listOf("file:///second.png"), window.collectUrls(plan, listOf(first, second), 0, 2))
        val edited = second.copy(messages = listOf(second.currentMessage.copy(
            parts = listOf(UIMessagePart.Image("file:///edited.png")),
        )))
        assertEquals(
            listOf("file:///edited.png", "file:///first.png"),
            window.collectUrls(plan, listOf(first, edited), 1, 3),
        )
    }

    @Test
    fun collectImagePrefetchUrlsExcludesGeneratingTailNode() {
        val older = node(UIMessagePart.Image("https://example.com/older.png"))
        val generatingTail = node(UIMessagePart.Image("https://example.com/tail.png"))
        val plan = ChatTimelinePlan(
            entries = emptyList(),
            lazyItemMessageIndexes = listOf(1, 0),
            lazyIndexByMessageIndex = mapOf(1 to 0, 0 to 1),
            postSendState = PostSendTimelineState(null, null, null, null, false),
            timelineLoading = true,
        )
        val excluded = generatingPrefetchExclusion(plan, listOf(older, generatingTail))
        assertEquals(generatingTail.id, excluded)

        val urls = TimelineImagePrefetchWindow().collectUrls(
            plan = plan,
            messageNodes = listOf(older, generatingTail),
            lazyFrom = 0,
            lazyTo = 1,
            excludedNodeId = excluded,
        )
        assertEquals(listOf("https://example.com/older.png"), urls)
    }
}
