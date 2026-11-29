package app.amber.core.context

import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import java.text.BreakIterator
import java.util.Locale

/** Single-line preview shared by the quote card and local user-turn context. */
internal fun UIMessage.quotePreview(maxChars: Int = 80): String {
    if (maxChars <= 0) return ""
    val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }
    val safe = ContextFactRedaction.redact(text).replace(Regex("\\s+"), " ").trim()
    if (safe.length <= maxChars) return safe

    val characters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(safe) }
    val limit = characters.next(maxChars)
    if (limit == BreakIterator.DONE || limit == safe.length) return safe
    return safe.substring(0, characters.previous()).trimEnd() + "…"
}
