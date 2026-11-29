package app.amber.feature.ui.components.richtext

import app.amber.feature.ui.components.media.ChatVideo
import app.amber.feature.ui.components.media.webMediaUri
import app.amber.feature.ui.components.richtext.tree.MdNode
import app.amber.feature.ui.components.richtext.tree.MdNodeType

private val videoExtensions = setOf("mp4", "mov", "m4v", "m3u8")

internal fun standaloneMarkdownVideo(paragraph: MdNode, source: String): ChatVideo? {
    if (paragraph.type != MdNodeType.Paragraph || paragraph.parent?.type != MdNodeType.Root) return null
    val link = paragraph.children.firstOrNull { it.type == MdNodeType.Link } ?: return null
    if (source.getOrNull(link.startOffset) != '[' ||
        !source.isBlankBetween(paragraph.startOffset, link.startOffset) ||
        !source.isBlankBetween(link.endOffset, paragraph.endOffset) ||
        link.findChildOfTypeRecursive(MdNodeType.Image) != null
    ) return null
    val url = link.linkHref?.removeSurrounding("<", ">") ?: return null
    val uri = webMediaUri(url) ?: return null
    if (uri.path.substringAfterLast('/').substringAfterLast('.', "").lowercase() !in videoExtensions) return null
    return ChatVideo(url, title = link.linkLabel?.removeSurrounding("[", "]")?.takeIf { it.isNotBlank() })
}

internal data class MarkdownImage(val url: String, val label: String, val sourceUrl: String?)
internal data class MarkdownGallery(val last: Int, val images: List<MarkdownImage>)

private fun String.isBlankBetween(start: Int, end: Int): Boolean =
    (start until end).all { this[it].isWhitespace() }

private fun markdownImage(node: MdNode, source: String): MarkdownImage? {
    val image = when (node.type) {
        MdNodeType.Image -> node
        MdNodeType.Link -> node.findChildOfTypeRecursive(MdNodeType.Image)?.takeIf {
            it.startOffset == node.startOffset + 1 && source.getOrNull(it.endOffset) == ']'
        } ?: return null
        else -> return null
    }
    val url = image.imageSrc?.removeSurrounding("<", ">") ?: return null
    if (!url.startsWith("data:image/") && webMediaUri(url) == null) return null
    val sourceUrl = if (node.type == MdNodeType.Link) node.linkHref?.removeSurrounding("<", ">") else null
    return MarkdownImage(url, image.linkLabel.orEmpty().removeSurrounding("[", "]"), sourceUrl?.takeIf { webMediaUri(it) != null })
}

// Each paragraph owns its galleries. Preserve all nodes outside a run, including punctuation.
internal fun markdownGalleries(paragraph: MdNode, source: String): Map<Int, MarkdownGallery> = buildMap {
    val images = mutableListOf<MarkdownImage>()
    var first = -1
    var last = -1
    fun flush() {
        if (images.size > 1 || images.firstOrNull()?.sourceUrl != null) {
            put(first, MarkdownGallery(last, images.toList()))
        }
        images.clear()
    }
    paragraph.children.forEachIndexed { index, child ->
        val image = markdownImage(child, source) ?: return@forEachIndexed
        if (images.isNotEmpty() && !source.isBlankBetween(paragraph.children[last].endOffset, child.startOffset)) flush()
        if (images.isEmpty()) first = index
        images.add(image)
        last = index
    }
    flush()
}
