package app.amber.feature.ui.components.message

import androidx.compose.runtime.staticCompositionLocalOf
import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.tools.SafeMediaSourceResolver
import java.io.File

internal val LocalGenUiMedia = staticCompositionLocalOf<() -> GenUiTurnImages> { { GenUiTurnImages("", emptyList()) } }

class GenUiLocalImage internal constructor(val file: File, val mime: String)

internal data class GenUiTurnImages(val conversationId: String, val urls: List<String>) {
    // Only actual attachment parts can grant access. Never interpret model HTML or mediaRef as a path.
    fun resolve(filesDir: File): Map<String, GenUiLocalImage> = buildMap {
        val root = filesDir.canonicalFile
        val allowed = setOf(root.resolve("upload"), root.resolve("chat_images/$conversationId"))
        urls.forEachIndexed { index, url ->
            val file = SafeMediaSourceResolver.parseFileUri(url) ?: return@forEachIndexed
            // The application root itself may have a platform alias. Resolve the directory first,
            // then reject a symlink in the final component even if its target is another upload.
            val directory = runCatching { file.parentFile?.canonicalFile }.getOrNull() ?: return@forEachIndexed
            if (directory !in allowed) return@forEachIndexed
            val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return@forEachIndexed
            if (!canonical.isFile || canonical != directory.resolve(file.name)) return@forEachIndexed
            // Ignore the filename extension. Sniff the image signature from the validated file.
            val mime = SafeMediaSourceResolver.guessMimeType("", canonical)
            if (mime in setOf("image/png", "image/jpeg", "image/webp", "image/gif")) {
                put("image${index + 1}", GenUiLocalImage(canonical, mime))
            }
        }
    }

    companion object {
        fun current(conversationId: String, index: Int, at: (Int) -> UIMessage): GenUiTurnImages {
            val first = (index downTo 0).firstOrNull { at(it).role == MessageRole.USER }
                ?: return GenUiTurnImages(conversationId, emptyList())
            val urls = buildList {
                for (i in first..index) {
                    for (part in at(i).parts) {
                        if (i == first && part is UIMessagePart.Image) add(part.url)
                        if (part is UIMessagePart.Tool && part.toolName == "generate_image") {
                            part.output.filterIsInstance<UIMessagePart.Image>().forEach { add(it.url) }
                        }
                    }
                }
            }
            return GenUiTurnImages(conversationId, urls.distinct())
        }
    }
}
