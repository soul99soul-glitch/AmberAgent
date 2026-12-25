package app.amber.feature.ui.components.media

import app.amber.ai.ui.UIMessage
import app.amber.feature.voice.VoiceCallRuntimeRegistry
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], application = android.app.Application::class)
class LinkedChatMediaTest {
    private val id = "Test_123-45"
    private val link = "[着陆实录](https://youtu.be/$id?t=37s&autoplay=1)"

    @Test
    fun historicalLinksKeepTextAndDeduplicateById() {
        val links = listOf(link, "演示：https://www.youtube.com/watch?v=$id", "https://m.youtube.com/shorts/$id")
        links.forEach { assertEquals(it, 1, assistantMediaDisplay(it).cards.size) }
        val source = links.joinToString("\n\n<amber-split/>\n\n")
        val display = assistantMediaDisplay(source)
        assertEquals(source, display.text)
        val video = display.cards.single() as LinkedChatMedia.YouTube
        assertEquals("https://www.youtube.com/embed/$id?playsinline=1&start=37", video.embed)
        assertEquals("https://youtu.be/$id?t=37s&autoplay=1", video.original)
        for (url in listOf("https://youtube.com.example.org/watch?v=$id", "https://youtu.be/$id/other",
            "https://user@youtube.com/watch?v=$id", "https://youtu.be:8080/$id", "javascript://youtu.be/$id",
            "https://youtube.com/playlist?list=$id", "https://youtube.com/embed/$id%2F", "https://youtu.be/short")) {
            assertNull(url, youtubeVideo(url))
        }
    }

    @Test
    fun onlyStandaloneMatchingPlayerIsHidden() {
        val frame = "<iframe width='100%' src='https://www.youtube.com/embed/$id' allowfullscreen></iframe>"
        val html = "<!doctype html><html><head><style>body{margin:0}</style></head><body><div>$frame</div></body></html>"
        val prefix = "前文\n\n<amber-split/>\n\n$link\n\n"
        for (payload in listOf(""""widget_code":"$html"""", """"html":"$html"""", """"spec":{"html":"$html"}""")) {
            val widget = "~~~show-widget\n" + """{"title":"示例","renderer":"html",$payload}""" + "\n~~~"
            val raw = prefix + widget + "\n\n结尾"
            val message = UIMessage.assistant(raw)
            val display = assistantMediaDisplay(message.toText())
            assertFalse(display.text, display.text.contains("show-widget"))
            assertTrue(display.text.contains(link) && display.text.contains("结尾"))
            assertEquals(1, display.cards.size)
            assertEquals(raw, message.toText())
            for (keep in listOf(widget, "`$link`\n\n$widget", raw.replace("embed/Test", "embed/Next"),
                raw.replace("show-widget", "json"), prefix + "````markdown\n$widget\n````",
                raw.replace("</body>", "说明</body>"), raw.replace("</body>", "$frame</body>"),
                raw.replace("</body>", "<script>void 0</script></body>"))) {
                assertEquals(keep, assistantMediaDisplay(keep).text)
            }
        }
    }

    @Test
    fun audioUsesPathOnlyAndExcludesCode() {
        val url = "https://example.org/clip.M4A?token=abc%2B"
        for (text in listOf("请听：$url。", "[讲解]($url)", "<$url>")) {
            val display = assistantMediaDisplay(text)
            assertEquals(text, display.text)
            assertEquals(text, url, (display.cards.single() as LinkedChatMedia.Audio).part.url)
        }
        for (text in listOf("`$link`", "`[讲解]($url)`", "```html\n$url\n```",
            "[文件](file:///file.mp3)", "https://example.org?name=a.mp3", "![图]($url)")) {
            assertTrue(text, assistantMediaDisplay(text).cards.isEmpty())
        }
    }

    @Test
    fun punctuationAfterBareLinksNeverBecomesPartOfTheTarget() {
        val text = "演示：https://youtu.be/$id，推荐看\n\n请听（https://example.org/clip.m4a）后文"
        val display = assistantMediaDisplay(text)
        assertEquals(text, display.text)
        assertEquals("https://youtu.be/$id", (display.cards.first() as LinkedChatMedia.YouTube).original)
        assertEquals("https://example.org/clip.m4a", (display.cards.last() as LinkedChatMedia.Audio).part.url)
        val link = assistantMediaDisplay("[**曲名**](https://example.org/title.mp3)")
        assertEquals("曲名", (link.cards.single() as LinkedChatMedia.Audio).part.fileName)
    }

    @Test
    fun oldPlayerCannotReleaseSuccessorAndCallBlocksPlayback() {
        var stopped = 0
        val first: () -> Unit = { stopped++ }
        val next: () -> Unit = { stopped++ }
        try {
            assertTrue(ChatMediaPlayback.claim(first))
            assertTrue(ChatMediaPlayback.claim(next))
            ChatMediaPlayback.release(first)
            assertTrue(ChatMediaPlayback.claim(first))
            assertEquals(2, stopped)
            VoiceCallRuntimeRegistry.activate("media")
            assertEquals(3, stopped)
            assertFalse(ChatMediaPlayback.claim(next))
        } finally {
            VoiceCallRuntimeRegistry.deactivate("media")
            ChatMediaPlayback.release(first)
            ChatMediaPlayback.release(next)
        }
    }
}
