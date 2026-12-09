package app.amber.feature.chat.impl

import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.ai.ui.canResumeToolExecution
import app.amber.feature.chat.api.StreamToolState
import app.amber.feature.chat.api.ToolStateSnapshot
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetEncoder
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/**
 * Total streamed character count of the message's generated content.
 * Used as the 512-char coalescing signal for stream checkpoints.
 */
fun UIMessage.streamContentLength(): Long {
    var total = 0L
    parts.forEach { part ->
        when (part) {
            is UIMessagePart.Text -> total += part.text.length
            is UIMessagePart.Reasoning -> total += part.reasoning.length
            is UIMessagePart.Tool -> total += part.toolName.length + part.input.length
            else -> Unit
        }
    }
    return total
}

/**
 * Stable content hash of the message parts. Deterministic across process
 * restarts so recovery can compare the persisted tail against the last
 * checkpoint and detect a stale (partially lost) tail.
 */
fun UIMessage.streamPartsHash(): String {
    val md = MessageDigest.getInstance("SHA-256")
    val scratch = ByteBuffer.allocate(STREAM_HASH_SCRATCH_BYTES)
    val encoder = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPLACE)
    parts.forEach { part ->
        when (part) {
            is UIMessagePart.Text -> {
                md.updateAscii("t|")
                md.updateUtf8(part.text, encoder, scratch)
            }
            is UIMessagePart.Reasoning -> {
                md.updateAscii("r|")
                md.updateUtf8(part.reasoning, encoder, scratch)
            }
            is UIMessagePart.Tool -> {
                md.updateAscii("c|")
                md.updateUtf8(part.toolCallId, encoder, scratch)
                md.update(PIPE_BYTE)
                md.updateUtf8(part.toolName, encoder, scratch)
                md.update(PIPE_BYTE)
                md.updateUtf8(part.input, encoder, scratch)
                md.update(PIPE_BYTE)
                md.updateUtf8(part.approvalState::class.simpleName ?: "null", encoder, scratch)
                md.update(PIPE_BYTE)
                md.updateAscii(part.output.size.toString())
            }
            is UIMessagePart.Image -> {
                md.updateAscii("i|")
                md.updateUtf8(part.url, encoder, scratch)
            }
            else -> {
                md.updateUtf8(part::class.simpleName ?: "null", encoder, scratch)
                md.update(PIPE_BYTE)
            }
        }
        md.update(NUL_BYTE)
    }
    val digest = md.digest()
    return buildString(32) {
        for (i in 0 until 16) {
            val b = digest[i].toInt() and 0xff
            if (b < 0x10) append('0')
            append(b.toString(16))
        }
    }
}

private const val STREAM_HASH_SCRATCH_BYTES = 4_096
private const val PIPE_BYTE: Byte = '|'.code.toByte()
private const val NUL_BYTE: Byte = 0

private fun MessageDigest.updateAscii(value: String) {
    for (i in value.indices) {
        update(value[i].code.toByte())
    }
}

/** Use the platform UTF-8 replacement semantics for partially streamed surrogate pairs. */
private fun MessageDigest.updateUtf8(value: String, encoder: CharsetEncoder, scratch: ByteBuffer) {
    val chars = CharBuffer.wrap(value)
    encoder.reset()
    do {
        val result = encoder.encode(chars, scratch, true)
        scratch.flip()
        update(scratch)
        scratch.clear()
    } while (result.isOverflow)
}

/** Snapshot of every tool call's lifecycle state on the streaming tail. */
fun UIMessage.toolStateSnapshots(): List<ToolStateSnapshot> = getTools().map { tool ->
    ToolStateSnapshot(
        toolCallId = tool.toolCallId,
        toolName = tool.toolName,
        state = when {
            tool.isExecuted -> StreamToolState.EXECUTED
            tool.isPending -> StreamToolState.PENDING_APPROVAL
            tool.approvalState.canResumeToolExecution() -> StreamToolState.RESUMABLE
            else -> StreamToolState.STREAMING
        },
    )
}
