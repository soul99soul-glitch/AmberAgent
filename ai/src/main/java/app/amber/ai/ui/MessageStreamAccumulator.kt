package app.amber.ai.ui

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import app.amber.ai.core.MessageRole
import app.amber.ai.core.TokenUsage
import app.amber.ai.core.merge
import app.amber.ai.provider.Model
import kotlin.time.Clock
import kotlin.time.Instant

class MessageStreamAccumulator(
    initialMessages: List<UIMessage>,
    private val model: Model? = null,
) {
    init {
        require(initialMessages.isNotEmpty()) {
            "messages must not be empty"
        }
    }

    private val prefix = initialMessages.dropLast(1).toMutableList()
    private var active = MutableMessage.from(initialMessages.last())

    fun append(chunk: MessageChunk) {
        // Usage often arrives as a final empty-choices chunk (stream_options.include_usage).
        val choice = chunk.choices.getOrNull(0)
        if (choice == null) {
            chunk.usage?.let { usage ->
                active.usage = active.usage.merge(usage)
            }
            return
        }
        val finalMessage = choice.message
        if (choice.delta == null && finalMessage != null) {
            replaceActive(finalMessage)
            chunk.usage?.let { usage ->
                active.usage = active.usage.merge(usage)
            }
            return
        }
        val delta = choice.delta ?: choice.message ?: run {
            // 结束 chunk 可能只有 finishReason + usage（如 Gemini MAX_TOKENS
            // 无 content）——提前 return 前不能把 usage 丢掉
            chunk.usage?.let { usage ->
                active.usage = active.usage.merge(usage)
            }
            return
        }

        if (active.role != delta.role) {
            prefix += active.snapshot()
            active = MutableMessage(
                source = UIMessage(
                    modelId = model?.id,
                    role = delta.role,
                    parts = emptyList()
                )
            )
        }

        active.append(delta)
        chunk.usage?.let { usage ->
            active.usage = active.usage.merge(usage)
        }
    }

    fun snapshot(): List<UIMessage> = prefix + active.snapshot()

    private fun replaceActive(message: UIMessage) {
        val replacement = message.copy(modelId = message.modelId ?: model?.id)
        if (active.role != replacement.role) {
            prefix += active.snapshot()
        }
        active = MutableMessage.from(replacement)
    }

    private class MutableMessage(
        private val source: UIMessage,
    ) {
        val role: MessageRole = source.role
        private val parts = source.parts.map { it.toMutablePart() }.toMutableList()
        private var annotations = source.annotations
        var usage: TokenUsage? = source.usage

        fun append(delta: UIMessage) {
            val hadReasoning = parts.any { it is MutablePart.Reasoning }
            val deltaHasReasoningContent = delta.parts.any { it.isReasoningContentDelta() }
            val deltaClosesReasoning = delta.parts.any { it.isReasoningCloseDelta() }

            val imagesBeforeDelta = parts.filterIsInstance<MutablePart.Image>()

            delta.parts.forEach { deltaPart ->
                when (deltaPart) {
                    is UIMessagePart.Text -> appendText(deltaPart)
                    is UIMessagePart.Image -> appendImage(deltaPart, imagesBeforeDelta)
                    is UIMessagePart.Reasoning -> appendReasoning(deltaPart)
                    is UIMessagePart.Tool -> appendTool(deltaPart)
                    else -> println("delta part append not supported: $deltaPart")
                }
            }

            if (hadReasoning && !deltaHasReasoningContent && deltaClosesReasoning) {
                parts.replaceAll { part ->
                    if (part is MutablePart.Reasoning && part.finishedAt == null) {
                        part.copy(finishedAt = Clock.System.now())
                    } else {
                        part
                    }
                }
            }

            if (delta.annotations.isNotEmpty()) {
                // append + dedupe: grounding/citation 可能增量到达或重发全量, 整体替换会丢失先前条目
                annotations = (annotations + delta.annotations).distinct()
            }
        }

        fun snapshot(): UIMessage = source.copy(
            parts = parts.map { it.snapshot() }.coalesceStreamParts(),
            annotations = annotations,
            usage = usage,
        )

        private fun appendText(deltaPart: UIMessagePart.Text) {
            if (deltaPart.text.isEmpty() && !deltaPart.metadata.hasThoughtSignature()) return

            val lastPart = parts.lastOrNull()
            // Gemini signatures bind individual wire parts, including empty text.
            if (lastPart is MutablePart.Text &&
                !lastPart.metadata.hasThoughtSignature() && !deltaPart.metadata.hasThoughtSignature()
            ) {
                lastPart.text.append(deltaPart.text)
                lastPart.metadata = deltaPart.metadata ?: lastPart.metadata
            } else {
                parts += MutablePart.Text(
                    text = StreamingPartString(deltaPart.text),
                    metadata = deltaPart.metadata
                )
            }
        }

        private fun appendImage(
            deltaPart: UIMessagePart.Image,
            imagesBeforeDelta: List<MutablePart.Image>,
        ) {
            val imageParts = parts.filterIsInstance<MutablePart.Image>()
            val identity = deltaPart.streamIdentity()
            val target = if (identity != null) {
                imageParts.lastOrNull { it.streamIdentity() == identity }
            } else if (deltaPart.isCompleteStreamImage()) {
                null
            } else {
                // 无 identity 的图只允许并入"本 delta 之前"就存在的图
                // （承接上一 chunk 的流式分片）；同一 delta 里刚创建的
                // 无 identity 图是另一张完整图，拼接会把多图响应毁掉
                imagesBeforeDelta.lastOrNull { it.streamIdentity() == null }
            }
            if (target != null) {
                target.url.append(deltaPart.streamImageData())
                target.metadata = deltaPart.metadata ?: target.metadata
            } else {
                val image = deltaPart.asStreamImage()
                parts += MutablePart.Image(
                    url = StreamingPartString(image.url),
                    metadata = image.metadata,
                )
            }
        }

        private fun appendReasoning(deltaPart: UIMessagePart.Reasoning) {
            if (deltaPart.reasoning.isEmpty() && deltaPart.metadata == null) return

            val lastPart = parts.lastOrNull()
            if (lastPart is MutablePart.Reasoning &&
                lastPart.metadata.reasoningBlockId() == deltaPart.metadata.reasoningBlockId()
            ) {
                lastPart.reasoning.append(deltaPart.reasoning)
                if (deltaPart.reasoning.isNotEmpty()) {
                    lastPart.finishedAt = deltaPart.finishedAt
                } else if (deltaPart.finishedAt != null) {
                    lastPart.finishedAt = deltaPart.finishedAt
                }
                lastPart.metadata = mergeReasoningMetadata(lastPart.metadata, deltaPart.metadata)
            } else {
                parts += MutablePart.Reasoning(
                    reasoning = StreamingPartString(deltaPart.reasoning),
                    createdAt = deltaPart.createdAt,
                    finishedAt = deltaPart.finishedAt,
                    metadata = deltaPart.metadata
                )
            }
        }

        private fun appendTool(deltaPart: UIMessagePart.Tool) {
            val deltaStreamIndex = deltaPart.streamToolIndex()
            val deltaCallId = deltaPart.toolCallId
            var firstByIdIndex = -1
            var firstByStreamIndex = -1
            var lastCandidateIndex = -1
            for (i in parts.indices) {
                val candidate = parts[i] as? MutablePart.Tool ?: continue
                if (candidate.isExecuted) continue
                lastCandidateIndex = i
                if (firstByStreamIndex < 0 && deltaStreamIndex != null && candidate.streamToolIndex() == deltaStreamIndex) {
                    firstByStreamIndex = i
                }
                if (firstByIdIndex < 0 && deltaCallId.isNotBlank() && candidate.toolCallId == deltaCallId) {
                    firstByIdIndex = i
                }
            }
            val targetIdx = if (deltaCallId.isBlank()) {
                if (firstByStreamIndex >= 0) firstByStreamIndex
                else if (deltaStreamIndex == null) lastCandidateIndex
                else -1
            } else {
                if (firstByIdIndex >= 0) firstByIdIndex else firstByStreamIndex
            }
            if (targetIdx >= 0) {
                (parts[targetIdx] as MutablePart.Tool).mergeDelta(deltaPart)
                return
            }
            parts += MutablePart.Tool(deltaPart.withoutStreamArgsReplace())
        }

        companion object {
            fun from(message: UIMessage): MutableMessage = MutableMessage(message)
        }
    }

}

/** A part can outlive hundreds of UI flushes after its last provider delta. */
private class StreamingPartString(initial: String) {
    private var snapshot: String? = initial
    private var buffer: StringBuilder? = null

    fun append(fragment: String) {
        if (fragment.isEmpty()) return
        val builder = buffer ?: StringBuilder(checkNotNull(snapshot)).also { buffer = it }
        builder.append(fragment)
        snapshot = null
    }

    fun replace(value: String) {
        snapshot = value
        buffer = null
    }

    fun snapshot(): String {
        snapshot?.let {
            // Two flushes with no append: the immutable string can now own this part.
            buffer = null
            return it
        }
        return checkNotNull(buffer).toString().also { snapshot = it }
    }
}

private sealed interface MutablePart {
    fun snapshot(): UIMessagePart

    data class Text(
        val text: StreamingPartString,
        var metadata: JsonObject?,
    ) : MutablePart {
        override fun snapshot(): UIMessagePart = UIMessagePart.Text(
            text = text.snapshot(),
            metadata = metadata,
        )
    }

    data class Image(
        val url: StreamingPartString,
        var metadata: JsonObject?,
    ) : MutablePart {
        fun snapshotImage(): UIMessagePart.Image = UIMessagePart.Image(
            url = url.snapshot(),
            metadata = metadata,
        )

        fun streamIdentity(): String? = metadata.imageStreamIdentity()

        override fun snapshot(): UIMessagePart = snapshotImage()
    }

    data class Reasoning(
        val reasoning: StreamingPartString,
        val createdAt: Instant,
        var finishedAt: Instant?,
        var metadata: JsonObject?,
    ) : MutablePart {
        override fun snapshot(): UIMessagePart = UIMessagePart.Reasoning(
            reasoning = reasoning.snapshot(),
            createdAt = createdAt,
            finishedAt = finishedAt,
            metadata = metadata,
        )
    }

    class Tool(initial: UIMessagePart.Tool) : MutablePart {
        var toolCallId: String = initial.toolCallId
        val toolName: StreamingPartString = StreamingPartString(initial.toolName)
        val input: StreamingPartString = StreamingPartString(initial.input)
        private val output: MutableList<UIMessagePart> = initial.output.toMutableList()
        val approvalState: ToolApprovalState = initial.approvalState
        var streamIndex: Int? = initial.streamIndex
        var metadata: JsonObject? = initial.metadata
        private var cachedSnapshot: UIMessagePart.Tool? = initial

        val isExecuted: Boolean get() = output.isNotEmpty()

        fun streamToolIndex(): Int? =
            streamIndex ?: metadata?.get(STREAM_TOOL_INDEX_METADATA_KEY)?.jsonPrimitive?.intOrNull

        fun hasStreamFallbackId(): Boolean =
            metadata?.get(STREAM_TOOL_FALLBACK_ID_METADATA_KEY)?.jsonPrimitive?.booleanOrNull == true

        fun mergeDelta(deltaPart: UIMessagePart.Tool) {
            val replaceArgs = deltaPart.isStreamArgsReplace()
            val incoming = if (replaceArgs) deltaPart.withoutStreamArgsReplace() else deltaPart
            val currentUsesFallbackId = hasStreamFallbackId()
            val incomingUsesFallbackId = incoming.hasStreamFallbackId()
            toolCallId = when {
                currentUsesFallbackId && !incomingUsesFallbackId && incoming.toolCallId.isNotBlank() -> {
                    incoming.toolCallId
                }
                else -> toolCallId.ifBlank { incoming.toolCallId }
            }
            if (replaceArgs) {
                if (incoming.toolName.isNotBlank()) toolName.replace(incoming.toolName)
                if (incoming.input.isNotBlank()) input.replace(incoming.input)
            } else {
                toolName.append(incoming.toolName)
                input.append(incoming.input)
            }
            if (incoming.output.isNotEmpty()) {
                output.addAll(incoming.output)
            }
            streamIndex = incoming.streamIndex ?: streamIndex
            metadata = when {
                incomingUsesFallbackId && !currentUsesFallbackId -> metadata
                incoming.metadata != null -> incoming.metadata
                else -> metadata
            }
            cachedSnapshot = null
        }

        override fun snapshot(): UIMessagePart.Tool {
            cachedSnapshot?.let { return it }
            return UIMessagePart.Tool(
                toolCallId = toolCallId,
                toolName = toolName.snapshot(),
                input = input.snapshot(),
                output = if (output.isEmpty()) emptyList() else output.toList(),
                approvalState = approvalState,
                streamIndex = streamIndex,
                metadata = metadata,
            ).also { cachedSnapshot = it }
        }
    }

    data class Static(
        val part: UIMessagePart,
    ) : MutablePart {
        override fun snapshot(): UIMessagePart = part
    }
}

private fun UIMessagePart.toMutablePart(): MutablePart {
    return when (this) {
        is UIMessagePart.Text -> MutablePart.Text(
            text = StreamingPartString(text),
            metadata = metadata,
        )

        is UIMessagePart.Image -> MutablePart.Image(
            url = StreamingPartString(url),
            metadata = metadata,
        )

        is UIMessagePart.Reasoning -> MutablePart.Reasoning(
            reasoning = StreamingPartString(reasoning),
            createdAt = createdAt,
            finishedAt = finishedAt,
            metadata = metadata,
        )

        is UIMessagePart.Tool -> MutablePart.Tool(this)
        else -> MutablePart.Static(this)
    }
}

private fun UIMessagePart.isReasoningContentDelta(): Boolean =
    this is UIMessagePart.Reasoning && reasoning.isNotEmpty()

private fun UIMessagePart.isReasoningCloseDelta(): Boolean = when (this) {
    is UIMessagePart.Reasoning -> finishedAt != null
    is UIMessagePart.Text -> text.isNotEmpty()
    is UIMessagePart.Image -> url.isNotEmpty()
    is UIMessagePart.Tool -> true
    else -> false
}

private fun List<UIMessagePart>.coalesceStreamParts(): List<UIMessagePart> {
    val result = mutableListOf<UIMessagePart>()
    var pendingText: UIMessagePart.Text? = null
    var pendingExplicitEmptyReasoning: UIMessagePart.Reasoning? = null

    fun flushText() {
        pendingText?.let { result += it }
        pendingText = null
    }

    fun flushExplicitEmptyReasoning() {
        val marker = pendingExplicitEmptyReasoning ?: return
        if (result.none { it is UIMessagePart.Reasoning && it.hasExplicitReasoningContentField() }) {
            result += marker
        }
        pendingExplicitEmptyReasoning = null
    }

    for (part in this) {
        when (part) {
            is UIMessagePart.Text -> {
                if (part.text.isEmpty() && !part.metadata.hasThoughtSignature()) continue
                val previous = pendingText
                pendingText = if (previous == null ||
                    previous.metadata.hasThoughtSignature() || part.metadata.hasThoughtSignature()
                ) {
                    flushText()
                    part
                } else {
                    previous.copy(
                        text = previous.text + part.text,
                        metadata = part.metadata ?: previous.metadata,
                    )
                }
            }

            is UIMessagePart.Reasoning -> {
                if (part.reasoning.isBlank()) {
                    if (part.hasExplicitReasoningContentField()) {
                        pendingExplicitEmptyReasoning = pendingExplicitEmptyReasoning ?: part
                    } else if (!part.metadata.isNullOrEmpty()) {
                        flushText()
                        flushExplicitEmptyReasoning()
                        result += part
                    }
                } else {
                    flushText()
                    pendingExplicitEmptyReasoning = null
                    result += part
                }
            }

            else -> {
                flushText()
                flushExplicitEmptyReasoning()
                result += part
            }
        }
    }

    flushText()
    flushExplicitEmptyReasoning()
    return result
}
