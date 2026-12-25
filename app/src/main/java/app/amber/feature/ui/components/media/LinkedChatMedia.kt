package app.amber.feature.ui.components.media

import app.amber.ai.ui.UIMessagePart
import app.amber.core.utils.stripReasoningMarkdown
import app.amber.core.ai.generative.GenUiFenceClassifier
import app.amber.core.ai.generative.GenUiSegmentedFenceTag
import app.amber.core.ai.generative.GuizangHtmlDeckValidator
import app.amber.feature.ui.components.richtext.markdownJvmParser
import app.amber.feature.ui.components.richtext.tree.JvmMdNode
import app.amber.feature.ui.components.richtext.tree.MdNode
import app.amber.feature.ui.components.richtext.tree.MdNodeType
import app.amber.feature.ui.components.richtext.tree.textIn
import kotlinx.serialization.json.*
import org.jsoup.Jsoup

internal sealed interface LinkedChatMedia {
    data class YouTube(val id: String, val original: String, val start: Int?, val title: String?) : LinkedChatMedia {
        val embed get() = "https://www.youtube.com/embed/$id?playsinline=1" + (start?.let { "&start=$it" } ?: "")
    }
    data class Audio(val part: UIMessagePart.Audio) : LinkedChatMedia
}

private val videoId = Regex("[A-Za-z0-9_-]{11}")
private val audioExtensions = setOf("mp3", "m4a", "wav", "aac", "flac", "aiff", "caf")
private val plainUrl = Regex("""https?://[^\s<>"\x60\[\]，。！？；、'（）【】《》]+""", RegexOption.IGNORE_CASE)
private val punctuation = ".,;:!?)]}，。；：！？、）】》".toCharArray()

internal fun youtubeVideo(raw: String, title: String? = null): LinkedChatMedia.YouTube? {
    val uri = webMediaUri(raw) ?: return null
    if (uri.rawUserInfo != null || uri.rawAuthority != uri.host) return null
    val path = uri.rawPath.removePrefix("/").removeSuffix("/").split('/')
    val query = uri.rawQuery.orEmpty().split('&')
    val id = when (uri.host.lowercase()) {
        "youtu.be", "www.youtu.be" -> path.singleOrNull()
        "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com",
        "youtube-nocookie.com", "www.youtube-nocookie.com" -> when {
            path == listOf("watch") -> query.firstOrNull { it.startsWith("v=") }?.substringAfter('=')
            path.size == 2 && path.first() in setOf("shorts", "embed", "live") -> path.last()
            else -> null
        }
        else -> null
    } ?: return null
    if (!videoId.matches(id)) return null
    val start = query.firstOrNull { it.startsWith("start=") || it.startsWith("t=") }
        ?.substringAfter('=')?.removeSuffix("s")?.toIntOrNull()?.takeIf { it > 0 }
    return LinkedChatMedia.YouTube(id, raw, start, title)
}

internal data class AssistantMediaDisplay(val text: String, val cards: List<LinkedChatMedia> = emptyList())

/** Only project the assistant display. AST offsets refer to the original, unpreprocessed string. */
internal fun assistantMediaDisplay(text: String): AssistantMediaDisplay {
    if (!text.contains("://") || (!text.contains("youtu", true) && audioExtensions.none { text.contains(".$it", true) })) {
        return AssistantMediaDisplay(text)
    }
    val tree = runCatching { JvmMdNode(markdownJvmParser.buildMarkdownTreeFromString(text), text, null) }
        .getOrNull() ?: return AssistantMediaDisplay(text)
    val cards = linkedMapOf<String, LinkedChatMedia>()
    fun add(url: String, title: String?) {
        val uri = webMediaUri(url) ?: return
        if (uri.rawUserInfo != null) return
        val video = youtubeVideo(url, title)
        if (video != null) cards.putIfAbsent(video.id, video)
        else if (uri.path.substringAfterLast('/').substringAfterLast('.', "").lowercase() in audioExtensions) {
            cards.putIfAbsent(url, LinkedChatMedia.Audio(UIMessagePart.Audio(url, fileName = title.orEmpty(), mime = "audio/*")))
        }
    }
    fun visit(node: MdNode) {
        when (node.type) {
            MdNodeType.CodeBlock, MdNodeType.InlineCode, MdNodeType.HtmlBlock, MdNodeType.InlineHtml,
            MdNodeType.Image, MdNodeType.MathBlock, MdNodeType.MathInline -> Unit
            MdNodeType.Link -> {
                if (node.findChildOfTypeRecursive(MdNodeType.Image) != null) return
                val href = node.linkHref?.removeSurrounding("<", ">")
                val url = href ?: plainUrl.find(node.textIn(text))?.value?.trimEnd(*punctuation) ?: return
                val label = node.linkLabel?.removeSurrounding("[", "]")?.takeIf { it != url }
                    ?.stripReasoningMarkdown()?.trim()?.takeIf(String::isNotEmpty)
                add(url, label)
            }
            MdNodeType.Text -> plainUrl.findAll(node.textIn(text)).forEach { add(it.value.trimEnd(*punctuation), null) }
            else -> node.children.forEach(::visit)
        }
    }
    visit(tree)
    if (cards.isEmpty()) return AssistantMediaDisplay(text)
    val display = if (!text.contains("show-widget", true)) text else StringBuilder(text).apply {
        for (node in tree.children.asReversed()) {
            if (!node.isFencedCode) continue
            val id = dedicatedPlayerId(node.textIn(text)) ?: continue
            if (cards[id] is LinkedChatMedia.YouTube) delete(node.startOffset, node.endOffset)
        }
    }.toString()
    return AssistantMediaDisplay(display, cards.values.toList())
}

private fun dedicatedPlayerId(fence: String): String? {
    val lines = fence.trimEnd().lines()
    val opening = GenUiFenceClassifier.parseOpeningFence(lines.first()) ?: return null
    if (opening.genUiTag != GenUiSegmentedFenceTag.SHOW_WIDGET || lines.size < 3 ||
        !GenUiFenceClassifier.isClosingFence(lines.last(), opening.marker, opening.runLength)) return null
    val obj = runCatching { Json.parseToJsonElement(lines.drop(1).dropLast(1).joinToString("\n")).jsonObject }
        .getOrNull() ?: return null
    val renderer = (obj["renderer"] as? JsonPrimitive)?.contentOrNull ?: "html"
    if (!renderer.equals("html", true) && !GuizangHtmlDeckValidator.isRenderer(renderer)) return null
    if ("actions" in obj && (obj["actions"] as? JsonArray)?.isEmpty() != true) return null
    val spec = obj["spec"] as? JsonObject
    val html = listOf(obj["html"], obj["widget_code"], spec?.get("html"))
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.singleOrNull() ?: return null
    val doc = Jsoup.parse(html)
    val frame = doc.select("iframe").singleOrNull() ?: return null
    if (frame.hasAttr("srcdoc") || frame.html().isNotBlank()) return null
    val src = frame.attr("src")
    val video = youtubeVideo(src) ?: return null
    if (webMediaUri(src)?.rawPath != "/embed/${video.id}") return null
    frame.remove()
    doc.select("title,style,meta").remove()
    if (doc.body().text().isNotBlank() || doc.select("*").any {
            it.tagName() !in setOf("#root", "html", "head", "body", "div", "section")
        }) return null
    return video.id
}
