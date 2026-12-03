package app.amber.core.ai.transformers

import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Projects persisted [UIMessagePart.CrossDeviceCard] parts into LLM-readable text (and inline
 * local image parts when available) during prompt construction without mutating stored messages.
 *
 * Guarantees that after delegating to Mac/Cloud or receiving a remote screen/file/handoff card,
 * switching back to the local Agent preserves full awareness of the card's content and images.
 */
object CrossDeviceCardContextTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages.map { message ->
            if (message.parts.none { it is UIMessagePart.CrossDeviceCard }) {
                message
            } else {
                val expanded = buildList {
                    message.parts.forEach { part ->
                        if (part is UIMessagePart.CrossDeviceCard) {
                            add(UIMessagePart.Text(part.toModelContextSummary()))
                            extractImageRefs(part).forEach { imageRef ->
                                add(UIMessagePart.Image(url = imageRef))
                            }
                        } else {
                            add(part)
                        }
                    }
                }
                message.copy(parts = expanded)
            }
        }
    }

    internal fun extractImageRefs(card: UIMessagePart.CrossDeviceCard): List<String> {
        val refs = mutableListOf<String>()
        val imageRef = card.payload["imageRef"]?.jsonPrimitive?.contentOrNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (imageRef != null) {
            refs.add(imageRef)
        } else {
            // F-lite fallback: expose posterRef (if local file URI) so the model can see recorded screen cover.
            card.payload["posterRef"]?.jsonPrimitive?.contentOrNull
                ?.trim()
                ?.takeIf { it.startsWith("file://") || it.startsWith("content://") }
                ?.let(refs::add)
        }
        val attachmentArrays = listOfNotNull(
            card.payload["attachments"] as? JsonArray,
            (card.payload["finalResult"] as? JsonObject)?.get("attachments") as? JsonArray,
        )
        attachmentArrays.forEach { attachments ->
            attachments.forEach { entry ->
                val obj = entry as? JsonObject ?: return@forEach
                val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val url = obj["localPath"]?.jsonPrimitive?.contentOrNull
                    ?: obj["url"]?.jsonPrimitive?.contentOrNull
                    ?: obj["imageRef"]?.jsonPrimitive?.contentOrNull
                if (mime.startsWith("image/", ignoreCase = true) && !url.isNullOrBlank()) {
                    refs.add(url.trim())
                }
            }
        }
        return refs.distinct()
    }
}
