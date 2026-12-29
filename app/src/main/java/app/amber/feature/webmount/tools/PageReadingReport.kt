package app.amber.feature.webmount.tools

import app.amber.feature.tools.aroundQuestion
import app.amber.feature.tools.matchesReadingSecret
import app.amber.feature.tools.pageNeedsImages
import app.amber.feature.tools.utf8Prefix
import app.amber.feature.tools.videoFocus
import java.net.URI
import kotlinx.serialization.json.*

internal class PageStopped(val reason: String) : Exception()

private val secretText = Regex(
    """(?i)(?:(?:^|[^a-z0-9])(?:set-cookie|cookie|authorization|proxy-authorization|sessdata|auth[_-]?token|access[_-]?token|refresh[_-]?token|bili[_-]?jct|dedeuserid|session[_-]?id|xsec[_-]?token|(?:api|auth)[_-]?key|password|signature|x-amz-[\w-]+|token|sig|sign)\s*["']?\s*[:=]|\bbearer\s+\S+|data:[^\s,]*;base64,|https?://[^/\s]+@)""",
)

internal fun safePageText(text: String): Boolean = !matchesReadingSecret(text, secretText::containsMatchIn)

private val loginPath = Regex("""(?i)(?:^|/)(?:login|log-in|sign[-_]?in|passport|captcha|challenge|oauth|authorize|verify)(?:[./]|$)""")

internal fun pageAddress(url: String): URI {
    val uri = runCatching { URI(url) }.getOrNull()
    if (uri == null || uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank() ||
        uri.userInfo != null || !safePageText(url)) throw PageStopped("仅支持不含凭据的网页链接。")
    if (loginPath.containsMatchIn(uri.path.orEmpty()) || loginPath.containsMatchIn(uri.fragment.orEmpty())) {
        throw PageStopped("页面需要登录或验证，请先在站点中处理。")
    }
    return uri
}

internal data class PageRequest(
    val url: String, val question: String?, val focus: String?, val ref: String?,
) {
    val wantsVideo = focus?.startsWith("time:") ?: Regex("视频|音频|播客|台词|字幕|video|audio|podcast", RegexOption.IGNORE_CASE)
        .containsMatchIn(question.orEmpty())
    val wantsImage = pageNeedsImages(question)

    companion object {
        fun parse(input: JsonElement): PageRequest {
            val args = input as? JsonObject ?: throw PageStopped("请提供网页链接。")
            for ((key, value) in args) {
                if (key !in setOf("url", "question", "focus", "source_ref") || value !is JsonPrimitive ||
                    !value.isString || value.content.isBlank() || !safePageText(value.content)) {
                    throw PageStopped("网页参数无效或包含敏感数据。")
                }
            }
            val url = args["url"]?.jsonPrimitive?.content?.trim() ?: throw PageStopped("请提供网页链接。")
            pageAddress(url)
            val focus = args["focus"]?.jsonPrimitive?.content
            if (focus != null && !Regex("""chapter:[1-9]\d{0,6}|element:[A-Za-z0-9_-]{1,128}""").matches(focus) &&
                !videoFocus.matches(focus)) throw PageStopped("请复制当前网页的章节、元素或视频时间锚点。")
            return PageRequest(url, args["question"]?.jsonPrimitive?.content?.utf8Prefix(4096),
                focus, args["source_ref"]?.jsonPrimitive?.content)
        }
    }
}

internal fun pageFailure(reason: String) = pageReport(PageMaterial("", emptyList(), listOf(reason)))

internal fun pageReport(
    material: PageMaterial,
    request: PageRequest? = null,
    ref: String? = null,
    images: List<String> = emptyList(),
    video: JsonObject? = null,
): JsonObject {
    val blocks = material.blocks
    val focus = request?.focus
    val limits = material.limitations.toMutableList()
    val outline = mutableListOf<JsonObject>()
    var chapter = 0
    val anchors = blocks.map { block ->
        val anchor = when {
            block.heading -> "chapter:${++chapter}"
            block.ref != null -> "element:${block.ref}"
            else -> null
        }
        if (anchor != null && (block.heading || block.caption || chapter == 0 || anchor == focus || outline.size < 6)) {
            outline += buildJsonObject { put("anchor", anchor); put("text", block.text.utf8Prefix(144)) }
        }
        anchor
    }
    val section = focus != null && !focus.startsWith("time:")
    val start = when {
        !section -> 0
        request.ref != null && request.ref != ref -> -1 // Never use the same ordinal in a replacement snapshot.
        else -> anchors.indexOf(focus)
    }
    val selected = when {
        start < 0 -> {
            limits.add("当前页面无法定位这一锚点，请使用返回的新目录。")
            emptyList()
        }
        focus?.startsWith("element:") == true -> listOf(blocks[start])
        section -> blocks.drop(start).take(1) + blocks.drop(start + 1).takeWhile { !it.heading }
        else -> blocks
    }
    val body = selected.joinToString("\n\n") { if (it.heading) "## ${it.text}" else it.text }
    val evidence = linkedSetOf<String>()
    if (material.title.isNotBlank()) evidence += "metadata"
    if (selected.any { !it.heading && !it.caption }) evidence += "text"
    if (images.isNotEmpty()) evidence += "images"
    val media = video?.takeIf { it["ok"] == JsonPrimitive(true) }?.get("excerpt")?.jsonPrimitive?.content.orEmpty()
    val videoEvidence = (video?.get("evidence") as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.content }
        .filter { it in setOf("subtitles", "asr", "frames") }
    val hasVideo = media.isNotBlank() && videoEvidence.isNotEmpty()
    if (hasVideo) evidence += videoEvidence
    (video?.get("limitations") as? JsonArray)?.forEach { limits += it.jsonPrimitive.content }
    val timed = focus?.startsWith("time:") == true
    val ok = if (timed) hasVideo else evidence.any { it != "metadata" }
    if (timed && !ok) limits.add(0, "未取得指定时段的视频证据。")
    if (!ok && limits.isEmpty()) limits += "未取得可核对的正文或图像。"
    val budget = if (focus == null) 10_240 else 49_152
    val extras = (images.map { "配图解读 · $it" } + listOfNotNull(media.takeIf { hasVideo }?.let { "视频节选 · $it" }))
        .joinToString("\n\n")
    fun encode(text: String, cut: Boolean) = buildJsonObject {
        put("ok", ok)
        put("source", "web")
        put("executor", "android_local")
        if (ref != null) put("source_ref", ref)
        if (material.title.isNotBlank()) put("title", material.title.utf8Prefix(384))
        put("outline", JsonArray(outline.take(if (cut) 6 else 20)))
        put("excerpt", text)
        put("evidence", buildJsonArray { evidence.forEach(::add) })
        put("limitations", buildJsonArray {
            limits.distinct().take(6).forEach { add(it.utf8Prefix(240)) }
            if (cut) add("内容较长，已节选，可按目录精读。")
        })
    }
    val full = listOf(body, extras).filter(String::isNotBlank).joinToString("\n\n")
    val report = encode(full, outline.size > 20)
    if (report.toString().encodeToByteArray().size <= budget) return report
    val relevant = body.aroundQuestion(request?.question, budget / 2)
    var low = 0
    var high = budget
    var best = encode("", true)
    while (low < high) {
        val mid = (low + high + 1) / 2
        val extra = extras.utf8Prefix(mid / 2)
        val article = relevant.utf8Prefix(mid - extra.encodeToByteArray().size)
        val candidate = encode(listOf(article, extra).filter(String::isNotBlank).joinToString("\n\n"), true)
        if (candidate.toString().encodeToByteArray().size <= budget) {
            best = candidate
            low = mid
        } else high = mid - 1
    }
    return if (low > 0) best else pageFailure("网页内容过大，无法安全返回节选。")
}
