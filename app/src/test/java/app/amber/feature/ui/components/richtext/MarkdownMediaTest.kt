package app.amber.feature.ui.components.richtext

import app.amber.feature.ui.components.richtext.tree.JvmMdNode
import app.amber.feature.ui.components.richtext.tree.MdNodeType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownMediaTest {
    private fun paragraphs(source: String) = JvmMdNode(markdownJvmParser.buildMarkdownTreeFromString(source), source, null)
        .children.filter { it.type == MdNodeType.Paragraph }

    @Test
    fun signedVideoLinksUseThePathAndKeepTheOriginalUrl() {
        for (extension in listOf("MP4", "mov", "M4v", "m3u8")) {
            val url = "https://media.example/目录/clip.$extension?sig=abc#t=10"
            val source = "[预览 🎞]($url)"
            val video = standaloneMarkdownVideo(paragraphs(source).single(), source)!!
            assertEquals("预览 🎞", video.title)
            assertEquals(url, video.url)
        }
    }

    @Test
    fun ordinaryLinksAndMixedParagraphsStayInline() {
        val file = "https://cdn.example/clip.mp4"
        for (source in listOf(
            "看 [视频]($file)", "[视频]($file) 结束", "[视频]($file) [二]($file)", file, "<$file>",
            "[网页](https://cdn.example/watch?id=clip.mp4)", "[本地](file:///clip.mp4)",
            "[坏地址](https:///clip.mp4)", "`[代码]($file)`", "[![图](https://cdn.example/p.png)]($file)",
        )) assertNull(source, standaloneMarkdownVideo(paragraphs(source).single(), source))
    }

    @Test
    fun adjacentImagesGroupAcrossSpacesAndLineBreaksWithTheirOwnSources() {
        val a = "https://cdn.example/a.jpg"
        val b = "https://cdn.example/b.jpg"
        val page = "https://site.example/article"
        val source = "前文 ![一]($a)  \n[![二]($b)]($page) 尾注"
        val group = markdownGalleries(paragraphs(source).single(), source).values.single()
        assertEquals(listOf(MarkdownImage(a, "一", null), MarkdownImage(b, "二", page)), group.images)
    }

    @Test
    fun proseCodeAndParagraphBoundariesBreakImageRuns() {
        val image = "![a](https://cdn.example/a.jpg)"
        for (separator in listOf("文字", "，", " `code` ", "\n\n")) {
            val source = image + separator + image
            assertTrue(separator, paragraphs(source).all { markdownGalleries(it, source).isEmpty() })
        }
        val source = "`$image $image`"
        assertTrue(markdownGalleries(paragraphs(source).single(), source).isEmpty())
    }
}
