package app.amber.core.memory.prompt

import app.amber.core.memory.model.MemoryRecord
import app.amber.core.model.MemoryKind
import app.amber.core.model.MemoryScope
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal val MemoryRecord.isResident: Boolean
    get() = scope == MemoryScope.CORE && kind != MemoryKind.TOPIC

object MemoryPromptBuilder {
    const val PEER_MEMORY_GUIDANCE = "带 `[来自 <终端> 分身]` 的记忆来自另一台终端的分身，你可以直接记得并参考，但涉及设备本地文件/应用/设置状态或与当前设备事实有出入时，以本机最新事实为准。"

    fun buildMemoryContext(
        records: List<MemoryRecord>,
        debug: Boolean = false,
        debugDetails: Map<Int, String> = emptyMap(),
        locale: Locale = Locale.ENGLISH,
        today: LocalDate = LocalDate.now(),
        userProfile: String? = null,
        onResidentChars: ((Int) -> Unit)? = null,
    ): String {
        if (records.isEmpty() && userProfile.isNullOrBlank()) {
            onResidentChars?.invoke(0)
            return ""
        }
        // Count only the actual rendered core lines, including metadata and line breaks.
        var residentChars = 0
        val prompt = buildString {
            appendLine("<memory_context>")
            appendLine("The following memories are relevant to the current request. If they conflict with the current user message, follow the current message.")
            if (records.any { !it.originDeviceName.isNullOrBlank() }) {
                appendLine(PEER_MEMORY_GUIDANCE)
                if (records.any { it.isResident && !it.originDeviceName.isNullOrBlank() }) {
                    residentChars += PEER_MEMORY_GUIDANCE.length + 1
                }
            }
            appendLine("Today is $today; use it when reasoning about relative dates inside memories.")
            appendLine("Use app locale ${locale.toLanguageTag().ifBlank { Locale.ENGLISH.toLanguageTag() }} for user-facing text.")
            userProfile?.trim()?.takeIf { it.isNotEmpty() }?.let { profile ->
                appendLine("<user_profile>")
                appendLine(profile)
                appendLine("</user_profile>")
            }
            records.forEach { record ->
                val start = length
                append("- ")
                append("[")
                append(record.scope.wireName)
                append("/")
                append(record.kind.wireName)
                if (record.pinned) append("/pinned")
                append(" · ")
                append(recordDate(record.updatedAt))
                append("] ")
                if (record.kind == MemoryKind.TOPIC &&
                    !record.topicTitle.isNullOrBlank()
                ) {
                    append(record.topicTitle)
                    append(": ")
                }
                record.originDeviceName?.takeIf { it.isNotBlank() }?.let { append("[来自 $it 分身] ") }
                append(record.content.trim().replace("\n", " "))
                record.expiresAt?.let { expires ->
                    append(" (expires ")
                    append(recordDate(expires))
                    append(")")
                }
                if (debug) {
                    append(" (id=")
                    append(record.id)
                    append(", confidence=")
                    append("%.2f".format(record.confidence))
                    debugDetails[record.id]?.let { details ->
                        append(", ")
                        append(details)
                    }
                    append(")")
                }
                appendLine()
                if (record.isResident) residentChars += length - start
            }
            if (records.isEmpty()) appendLine()
            append("</memory_context>")
        }
        onResidentChars?.invoke(residentChars)
        return prompt
    }

    internal fun recordDate(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs.takeIf { it > 0 } ?: System.currentTimeMillis())
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
            .toString()
}
