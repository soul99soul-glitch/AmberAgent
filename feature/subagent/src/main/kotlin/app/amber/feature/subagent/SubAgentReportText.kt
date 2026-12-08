package app.amber.feature.subagent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private val dsmlTag = Regex("""<(/?)[｜|]DSML[｜|]([^<>]*)(?:>|(?=<)|\z)""", RegexOption.IGNORE_CASE)
private val partialDsmlTag = Regex("""</?[｜|](?:D(?:S(?:M(?:L)?)?)?)?\z""", RegexOption.IGNORE_CASE)
private val nameAttribute = Regex("""(?:^|\s)name\s*=\s*(?:"([^"]+)"|'([^']+)')""", RegexOption.IGNORE_CASE)
private val jsonString = Regex(""""(?:[^"\\]|\\.)*"""")

internal data class DecodedSubAgentReportText(
    val displayText: String,
    val summary: String = "",
    val findings: List<String> = emptyList(),
) {
    val hasReport: Boolean get() = summary.isNotBlank() || findings.isNotEmpty()
}

/** Renders old and streaming reports without exposing DeepSeek's tool-call markup. */
fun cleanSubAgentReportText(raw: String): String = decodeSubAgentReportText(raw).displayText

fun formatSubAgentReport(summary: String, findings: List<String>): String {
    if (findings.isEmpty()) return summary.trim()
    val existingLines = summary.lineSequence().map { it.trim().removePrefix("- ").removePrefix("* ") }.toSet()
    val items = findings.filter { it.isNotBlank() && it !in existingLines }.distinct()
    return listOf(summary.trim(), items.joinToString("\n") { "- $it" })
        .filter(String::isNotBlank)
        .joinToString("\n\n")
}

/** Recover report fields as data. No DSML invocation ever reaches the tool executor. */
internal fun decodeSubAgentReportText(raw: String): DecodedSubAgentReportText {
    val text = raw.withoutPartialDsmlTag()
    if (!text.contains("DSML", ignoreCase = true)) return DecodedSubAgentReportText(text)

    val visible = StringBuilder()
    var summary = ""
    var findings = emptyList<String>()
    var position = 0
    var inCalls = false
    var invocation: String? = null
    var parameter: String? = null

    fun consume(until: Int) {
        if (until == position) return
        val value = text.substring(position, until)
        if (invocation == SUBAGENT_REPORT_TOOL_NAME) {
            when (parameter) {
                "summary" -> {
                    val scalar = if (value.trimStart().startsWith('"')) value.trim().decodeJsonString() else null
                    val content = (scalar ?: value).withoutDsmlTags()
                    if (content.isNotBlank()) summary = content
                }
                "findings" -> {
                    val items = parseFindings(value).map(String::withoutDsmlTags).filter(String::isNotBlank)
                    if (items.isNotEmpty()) findings = items
                }
            }
        } else if (!inCalls && invocation == null && parameter == null) {
            visible.append(value)
        }
    }

    var foundTags = false
    for (tag in dsmlTag.findAll(text)) {
        foundTags = true
        consume(tag.range.first)
        position = tag.range.last + 1
        val closing = tag.groupValues[1].isNotEmpty()
        val body = tag.groupValues[2].trimStart()
        val tagName = body.takeWhile { it.isLetterOrDigit() || it == '_' }.lowercase()
        val name = if (closing) null else nameAttribute.find(body)?.let {
            it.groups[1]?.value ?: it.groups[2]?.value
        }?.trim()?.lowercase()
        when (tagName) {
            "calls", "tool_calls", "function_calls" -> {
                inCalls = !closing
                invocation = null
                parameter = null
            }
            "invoke" -> {
                invocation = if (closing) null else name.orEmpty()
                parameter = null
            }
            "parameter" -> parameter = if (closing) null else name.orEmpty()
        }
    }
    if (!foundTags) return DecodedSubAgentReportText(text)
    consume(text.length)

    val prose = visible.toString().trim()
    val report = if (summary in prose) prose else listOf(prose, summary)
        .filter(String::isNotBlank).joinToString("\n\n")
    return DecodedSubAgentReportText(formatSubAgentReport(report, findings), summary, findings)
}

internal fun SubAgentResult.withCleanReportFields(): SubAgentResult {
    val report = decodeSubAgentReportText(summary)
    return copy(
        summary = report.summary.ifBlank { report.displayText },
        findings = ((findings + report.findings).map(::cleanSubAgentReportText))
            .filter(String::isNotBlank).distinct(),
        evidence = evidence.map(::cleanSubAgentReportText).filter(String::isNotBlank),
        risks = risks.map(::cleanSubAgentReportText).filter(String::isNotBlank),
        recommendedNextSteps = recommendedNextSteps.map(::cleanSubAgentReportText).filter(String::isNotBlank),
        confidence = cleanSubAgentReportText(confidence),
        error = cleanSubAgentReportText(error),
    )
}

private fun parseFindings(value: String): List<String> {
    val array = value.trim()
    if (!array.startsWith('[')) return emptyList()
    val parsed = runCatching { Json.parseToJsonElement(array) as? JsonArray }.getOrNull()
    if (parsed != null) return parsed.mapNotNull {
        (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content
    }

    // An interrupted array can still contain complete leading JSON strings.
    val complete = mutableListOf<String>()
    var position = 1
    for (match in jsonString.findAll(array, startIndex = 1)) {
        val separator = array.substring(position, match.range.first).trim()
        val expectedSeparator = if (complete.isEmpty()) "" else ","
        if (separator != expectedSeparator) break
        complete.add(match.value.decodeJsonString() ?: break)
        position = match.range.last + 1
    }
    return complete
}

private fun String.decodeJsonString(): String? = runCatching { Json.decodeFromString<String>(this) }.getOrNull()

private fun String.withoutDsmlTags(): String = dsmlTag.replace(withoutPartialDsmlTag(), "").trim()

private fun String.withoutPartialDsmlTag(): String {
    val start = lastIndexOf('<')
    if (start < 0 || length - start !in 2..7) return this
    return if (partialDsmlTag.matches(substring(start))) substring(0, start) else this
}
