package app.amber.feature.tools

import kotlinx.serialization.json.*

internal fun String.utf8Prefix(limit: Int): String {
    val bytes = encodeToByteArray()
    if (bytes.size <= limit) return this
    var end = limit
    while (end > 0 && bytes[end].toInt() and 0xc0 == 0x80) end--
    return bytes.decodeToString(0, end)
}

internal fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

private fun JsonObject.strings(key: String) = (this[key] as? JsonArray).orEmpty()
    .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf(String::isNotBlank) }.distinct()

internal fun videoFailure(reason: String, source: String = "web") = failedReport(reason, source).toString()

internal fun failedReport(reason: String, source: String = "web") = buildJsonObject {
    put("ok", false)
    put("source", source)
    put("executor", "android_local")
    put("outline", JsonArray(emptyList()))
    put("excerpt", "")
    put("evidence", JsonArray(emptyList()))
    put("limitations", buildJsonArray { add(reason.utf8Prefix(1024)) })
}

private val timestamp = Regex("""^\[?([0-9]{1,6}):([0-5][0-9])(?::([0-5][0-9]))?]?""")

private fun seconds(text: String): Int? {
    val (_, first, second, third) = timestamp.find(text.trimStart())?.groupValues ?: return null
    val time = first.toLong() * 60 + second.toInt()
    return (if (third.isEmpty()) time else time * 60 + third.toInt())
        .takeIf { it in 0L until MAX_SECONDS }?.toInt()
}

private fun outline(raw: JsonObject, highlights: List<JsonObject>, transcript: String): List<JsonObject> {
    val entries = (raw["outline"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { item ->
        val anchor = item.string("anchor") ?: return@mapNotNull null
        val text = item.string("text") ?: return@mapNotNull null
        val range = videoFocus.matchEntire(anchor) ?: return@mapNotNull null
        val start = range.groupValues[1].toIntOrNull() ?: return@mapNotNull null
        val end = range.groupValues[2].toIntOrNull() ?: return@mapNotNull null
        if (end <= start || end > MAX_SECONDS) return@mapNotNull null
        buildJsonObject { put("anchor", anchor); put("text", text) }
    }
    if ("outline" in raw) return entries
    // v1 chapter starts and timestamped subtitles are real positions. Untimed text has no anchors.
    val chapters = highlights.mapNotNull { item ->
        seconds(item.string("time").orEmpty())?.let { it to item.string("text").orEmpty() }
    }
    val cues = chapters.ifEmpty {
        transcript.lineSequence().mapNotNull { line ->
            seconds(line)?.let { it to line.substringAfter(']').trim() }
        }.toList()
    }.distinctBy { it.first }.sortedBy { it.first }
    return cues.take(12).mapIndexed { index, (start, text) ->
        val end = minOf(cues.getOrNull(index + 1)?.first ?: MAX_SECONDS, start + 60)
        buildJsonObject { put("anchor", "time:$start-$end"); put("text", text.utf8Prefix(160)) }
    }
}

private fun VideoRequest.selectedTranscript(text: String, legacy: Boolean): String {
    if (!focused || text.isBlank()) return text
    val from = start ?: ((end ?: 60) - 60).coerceAtLeast(0)
    val to = end ?: MAX_SECONDS
    val lines = text.lines()
    if (lines.none { seconds(it) != null }) return if (legacy) "" else text
    return lines.filter { seconds(it)?.let { t -> t in from until to } == true }.joinToString("\n")
}

internal fun String.aroundQuestion(question: String?, maxBytes: Int): String {
    if (question.isNullOrBlank() || JsonPrimitive(this).toString().encodeToByteArray().size - 2 <= maxBytes) return this
    val terms = question.split(Regex("""[\s，。？！、,.?!]+""")).filter { it.length >= 2 }
    val hit = terms.firstNotNullOfOrNull { term -> indexOf(term, ignoreCase = true).takeIf { it >= 0 } } ?: return this
    val start = (hit - 240).coerceAtLeast(0)
    val line = lastIndexOf('\n', hit)
    return substring(if (line >= start) line + 1 else if (this[start].isLowSurrogate()) start + 1 else start)
}

internal fun videoReport(raw: JsonObject, request: VideoRequest, ref: String?): JsonObject {
    val budget = if (request.focused) 49_152 else 10_240
    val evidence = raw.strings("evidence").filter { it in setOf("metadata", "subtitles", "asr", "frames") }
    val limits = raw.strings("limitations").toMutableList()
    val original = raw.string("transcript_excerpt").orEmpty()
    val transcript = request.selectedTranscript(original, "excerpt" !in raw)
    val visual = raw.string("visual_notes").orEmpty()
    val highlights = (raw["highlights"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { h ->
        val time = h.string("time") ?: return@mapNotNull null
        val text = h.string("text") ?: return@mapNotNull null
        buildJsonObject { put("time", time); put("text", text) }
    }
    val directory = outline(raw, highlights, original)
    val excerpt = raw.string("excerpt") ?: listOf(transcript, visual).filter(String::isNotBlank).joinToString("\n\n")
        .ifBlank { if (request.focused) "" else highlights.joinToString("\n") { "[${it.string("time")}] ${it.string("text")}" } }
    val ok = raw["ok"] == JsonPrimitive(true) && evidence.any { it != "metadata" } && excerpt.isNotBlank()
    if (!ok) {
        val error = raw.string("error") ?: raw.string("message") ?: raw.string("reason") ?: (raw["error"] as? JsonObject)?.string("message")
        if (error != null) limits.add(error)
        if (limits.isEmpty()) limits.add(if (request.focused) "未取得指定时段的材料。" else "没有可用的字幕、转写或画面。")
    }
    fun encode(compact: Boolean, body: String) = buildJsonObject {
        put("ok", ok)
        put("source", if (request.attachment != null) "local"
            else raw.string("source")?.takeIf { it in setOf("web", "bilibili", "youtube") } ?: "web")
        put("executor", if (request.attachment != null) "android_local" else "mac_remote")
        if (ok && ref != null) put("source_ref", ref)
        for (key in listOf("title", "author")) raw.string(key)?.let { put(key, if (compact) it.utf8Prefix(256) else it) }
        (raw["duration_seconds"] as? JsonPrimitive)?.takeIf { !it.isString && it.doubleOrNull?.isFinite() == true }
            ?.let { put("duration_seconds", it) }
        put("outline", JsonArray(if (compact) directory.take(4).map {
            buildJsonObject { put("anchor", it.string("anchor")); put("text", it.string("text")?.utf8Prefix(96)) }
        } else directory))
        put("excerpt", body)
        put("evidence", buildJsonArray { evidence.forEach(::add) })
        if ("asr" in evidence) raw.string("asr_source")?.let { put("asr_source", it.utf8Prefix(128)) }
        put("limitations", buildJsonArray {
            if (compact) {
                limits.take(6).forEach { add(it.utf8Prefix(256)) }
                add("内容较长，已节选，可按目录分段精读。")
            } else limits.forEach(::add)
        })
        if (transcript.isNotBlank()) put("transcript_excerpt", if (compact) transcript.aroundQuestion(request.question, 512).utf8Prefix(512) else transcript)
        if (visual.isNotBlank()) put("visual_notes", if (compact) visual.utf8Prefix(384) else visual)
        put("highlights", JsonArray(if (compact) emptyList() else highlights))
    }

    var result = encode(false, excerpt)
    if (result.toString().encodeToByteArray().size > budget) {
        // Measure the escaped JSON, including the truncation note. Never clip serialized JSON.
        val room = budget - encode(true, "").toString().encodeToByteArray().size
        if (room <= 0) return failedReport("阅读结果过大，请缩小范围。")
        val selected = excerpt.aroundQuestion(request.question, room)
        var low = 0
        var high = room
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (JsonPrimitive(selected.utf8Prefix(mid)).toString().encodeToByteArray().size - 2 <= room) low = mid
            else high = mid - 1
        }
        result = encode(true, selected.utf8Prefix(low))
        if (result.toString().encodeToByteArray().size > budget) return failedReport("阅读结果过大，请缩小范围。")
    }
    return result
}
