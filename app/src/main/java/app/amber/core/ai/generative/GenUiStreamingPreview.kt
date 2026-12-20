package app.amber.core.ai.generative

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart

/** Round-local projection. Preview data never enters model history, tool output or persistent metadata. */
internal class GenUiStreamingPreview(private val fences: Boolean, private val tools: Boolean) {
    private var fenceKey = ""
    private var reducer: GenUiStreamReducer? = null

    fun project(messages: List<UIMessage>): List<UIMessage> {
        val message = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return messages
        val id = message.id.toString()
        val snapshot = when {
            fences -> fence(message, id)
            tools -> {
                val tool = message.getTools().singleOrNull { !it.isExecuted } ?: return messages
                if (tool.toolName != GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME || tool.toolCallId.isBlank()) return messages
                val prefix = completeToolPrefix(tool.input) ?: return messages
                GenUiStreamReducer.fromRenderNativeToolInput(
                    prefix, "native_${tool.toolCallId}", id, tool.toolCallId, isSealed = false,
                ).snapshot
            }
            else -> null
        } ?: return messages
        if (snapshot.root !in snapshot.nodes || snapshot.mode != GenUiNativeContract.MODE_NATIVE) return messages
        return messages.dropLast(1) + message.copy(nativePreviewJson = snapshot.toJsonString())
    }

    private fun fence(message: UIMessage, id: String): GenUiSurfaceSnapshot? {
        var counter = 0
        for (part in message.parts) {
            if (part !is UIMessagePart.Text || "genui" !in part.text) continue
            val index = counter++
            val match = GenUiFenceClassifier.findTopLevelOpeningFence(part.text) {
                it.genUiTag == GenUiSegmentedFenceTag.GENUI && it.genUiTag.supportsInlineStreamingPreview
            } ?: continue
            val key = "fence_${id.take(8)}_p${index}_1"
            if (fenceKey != key) {
                fenceKey = key
                reducer = GenUiStreamReducer(key, id, allowLiveMode = false)
            }
            val end = GenUiFenceClassifier.findClosingFenceAfter(
                part.text, match.nextLineStart, match.opening.marker, match.opening.runLength,
            )?.first ?: part.text.length
            if (end - match.nextLineStart > GenUiNativeContract.MAX_NATIVE_BYTES) return null
            return reducer?.feedCumulativeText(part.text.substring(match.nextLineStart, end))?.snapshot
        }
        return null
    }

    /** Only close the outer envelope at complete members. Never invent a partial node, string or number. */
    private fun completeToolPrefix(raw: String): String? {
        if (raw.length > GenUiNativeContract.MAX_NATIVE_BYTES) return null
        val stack = ArrayDeque<Char>()
        var quoted = false
        var escaped = false
        var end = 0
        var suffix = ""
        for ((i, c) in raw.withIndex()) {
            if (quoted) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
                continue
            }
            when (c) {
                '"' -> quoted = true
                '{', '[' -> {
                    if (stack.size >= GenUiJsonSafetyScanner.MAX_JSON_NESTING) return null
                    stack.addLast(if (c == '{') '}' else ']')
                }
                '}', ']' -> {
                    if (stack.removeLastOrNull() != c) return null
                    if (stack.isEmpty()) return raw
                    if (stack.size <= 2) {
                        end = i + 1
                        suffix = stack.reversed().joinToString("")
                    }
                }
                ',' -> if (stack.size in 1..2) {
                    end = i
                    suffix = stack.reversed().joinToString("")
                }
            }
        }
        return if (end == 0) null else raw.substring(0, end) + suffix
    }
}
