package app.amber.core.memory.export

import app.amber.core.memory.model.MemoryKind
import app.amber.core.memory.model.MemoryRecord
import app.amber.core.memory.model.MemoryScope
import app.amber.core.memory.store.bucketForScope
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MemoryFrontmatterCodec {
    fun encode(record: MemoryRecord): String = buildString {
        appendLine("---")
        appendLine("id: ${quote(record.id.toString())}")
        appendLine("kind: ${quote(record.kind.wireName)}")
        appendLine("scope: ${quote(record.scope.wireName)}")
        appendLine("assistant_id: ${quote(record.assistantId)}")
        appendLine("local_only: ${record.localOnly}")
        appendLine("confidence: ${record.confidence}")
        appendLine("created_at: ${quote(formatTime(record.createdAt))}")
        appendLine("updated_at: ${quote(formatTime(record.updatedAt))}")
        record.expiresAt?.let { appendLine("expires_at: ${quote(formatTime(it))}") }
        record.sourceConversationId?.let { appendLine("source_conversation_id: ${quote(it)}") }
        appendLine("source_message_ids: [${record.sourceMessageIds.joinToString(", ") { quote(it) }}]")
        appendLine("supersedes_ids: [${record.supersedesIds.joinToString(", ")}]")
        record.topicTitle?.let { appendLine("topic_title: ${quote(it)}") }
        if (record.memberIds.isNotEmpty()) {
            appendLine("member_ids: [${record.memberIds.joinToString(", ")}]")
        }
        appendLine("pinned: ${record.pinned}")
        appendLine("archived: ${record.archived}")
        appendLine("---")
        appendLine()
        appendLine(record.content)
    }

    fun decode(text: String): MemoryRecord {
        // Delimiters are whole lines — a "---" inside a value must not split.
        val lines = text.lines()
        require(lines.firstOrNull()?.trim() == "---") { "Invalid memory frontmatter" }
        val closingIndex = lines.drop(1).indexOfFirst { it.trim() == "---" }
            .takeIf { it >= 0 }
            ?.plus(1)
            ?: throw IllegalArgumentException("Invalid memory frontmatter")
        val frontmatter = lines.subList(1, closingIndex)
            .mapNotNull { line ->
                val index = line.indexOf(':')
                if (index < 0) {
                    null
                } else {
                    line.take(index).trim() to line.drop(index + 1).trim()
                        .removeSurrounding("\"").unescapeScalar()
                }
            }
            .toMap()
        require(frontmatter.containsKey("kind")) { "Invalid memory frontmatter" }
        val content = lines.drop(closingIndex + 1).joinToString("\n").trim()
        val scope = MemoryScope.fromWireName(frontmatter["scope"])
        val kind = MemoryKind.fromWireName(frontmatter["kind"])
        return MemoryRecord(
            id = frontmatter["id"]?.toIntOrNull() ?: 0,
            content = content,
            scope = scope,
            kind = kind,
            assistantId = frontmatter["assistant_id"]?.takeIf { it.isNotBlank() } ?: bucketForScope(scope),
            localOnly = frontmatter["local_only"] == "true",
            sourceConversationId = frontmatter["source_conversation_id"],
            sourceMessageIds = parseInlineList(frontmatter["source_message_ids"].orEmpty()),
            supersedesIds = parseIntList(frontmatter["supersedes_ids"].orEmpty()),
            topicTitle = frontmatter["topic_title"],
            memberIds = parseIntList(frontmatter["member_ids"].orEmpty()),
            confidence = frontmatter["confidence"]?.toFloatOrNull() ?: 1f,
            pinned = frontmatter["pinned"] == "true",
            archived = frontmatter["archived"] == "true",
            createdAt = frontmatter["created_at"]?.let { Instant.parse(it).toEpochMilli() } ?: System.currentTimeMillis(),
            updatedAt = frontmatter["updated_at"]?.let { Instant.parse(it).toEpochMilli() } ?: System.currentTimeMillis(),
            expiresAt = frontmatter["expires_at"]?.let { Instant.parse(it).toEpochMilli() },
        )
    }

    private fun formatTime(timeMs: Long): String =
        Instant.ofEpochMilli(timeMs.takeIf { it > 0 } ?: System.currentTimeMillis())
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun quote(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun parseInlineList(value: String): List<String> =
        Regex("\"((?:\\\\.|[^\"])*)\"").findAll(value)
            .map { match -> match.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\") }
            .toList()

    private fun String.unescapeScalar(): String =
        replace("\\\"", "\"").replace("\\\\", "\\")

    private fun parseIntList(value: String): List<Int> =
        Regex("""-?\d+""").findAll(value)
            .mapNotNull { match -> match.value.toIntOrNull() }
            .toList()
}
