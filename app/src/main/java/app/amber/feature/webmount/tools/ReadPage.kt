package app.amber.feature.webmount.tools

import app.amber.feature.runtime.ContentDigest
import app.amber.feature.tools.isPrivateNetworkTarget
import app.amber.feature.tools.videoFocus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import org.jsoup.Jsoup

internal data class PageIdentity(val url: String, val sessionKey: String, val anonymous: Boolean)

internal interface PageBrowser {
    suspend fun open(url: String)
    suspend fun identity(): PageIdentity
    suspend fun call(method: String, args: JsonObject): JsonObject
    suspend fun recognize(ref: String, snapshot: Int): String?
}

private val loginWall = Regex("""(?i)请先登录|登录后(?:才|可|继续)|扫码登录|登录以继续|安全验证|验证码|人机验证|sign in to (?:continue|read)|log in to (?:continue|read)|verify you are human|captcha""")
private val privatePage = Regex("""(?i)仅自己可见|仅好友可见|仅关注者|仅本机|仅本人|私密|非公开|会员专享|付费可见|private (?:post|page|account|video)|subscribers only|members only|local only""")
private val elementId = Regex("""wmref_[A-Za-z0-9_]{1,100}|wm-[0-9]+""")
private val privatePath = Regex("""(?i)(?:^|/)(?:private|account|inbox|settings|drafts?|messages|my|me|studio|admin|dashboard)(?:[/?#.]|$)""")

/** Accept only an independently addressable public item. Never forward tracking parameters or a CDN URL. */
internal fun publicMediaUrl(url: String): String? {
    val uri = runCatching { pageAddress(url) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.port !in setOf(-1, 443) || uri.rawFragment != null) return null
    val path = uri.rawPath.removeSuffix("/")
    val params = uri.rawQuery.orEmpty().split('&').groupBy({ it.substringBefore('=') }, { it.substringAfter('=', "") })
    val host = uri.host.lowercase()
    return when (host) {
        "www.bilibili.com", "m.bilibili.com", "bilibili.com" -> {
            if (!Regex("/video/(?:BV[A-Za-z0-9]+|av[0-9]+)").matches(path)) return null
            val part = params["p"]?.let { values ->
                val n = values.singleOrNull()?.takeIf { Regex("[1-9][0-9]{0,6}").matches(it) } ?: return null
                "?p=$n"
            }.orEmpty()
            "https://www.bilibili.com$path$part"
        }
        "www.youtube.com", "m.youtube.com", "youtube.com", "youtu.be" -> {
            val id = when {
                host == "youtu.be" -> path.removePrefix("/")
                path == "/watch" -> params["v"]?.singleOrNull()
                path.startsWith("/shorts/") -> path.removePrefix("/shorts/")
                else -> null
            } ?: return null
            if (!Regex("[A-Za-z0-9_-]{1,64}").matches(id)) return null
            val time = params["t"]?.singleOrNull()?.takeIf { Regex("(?:[0-9]+h)?(?:[0-9]+m)?[0-9]+s?").matches(it) }
                ?: params["start"]?.singleOrNull()?.takeIf { Regex("[0-9]+").matches(it) }
            "https://www.youtube.com/watch?v=$id" + (time?.let { "&t=$it" } ?: "")
        }
        "www.xiaohongshu.com" -> "https://$host$path".takeIf { Regex("/explore/[a-fA-F0-9]+").matches(path) }
        "x.com" -> "https://$host$path".takeIf { Regex("/[A-Za-z0-9_]+/status/[0-9]+").matches(path) }
        else -> null
    }
}

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
private fun JsonObject.objects(key: String) = (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

/** Never click an expander. Flatten plain native disclosures in a detached DOM only. */
internal fun disclosureText(html: String): String? {
    val details = Jsoup.parseBodyFragment(html).body().children().singleOrNull() ?: return null
    if (details.tagName() != "details" || details.hasAttr("open") ||
        details.children().first()?.tagName() != "summary") return null
    val allowed = setOf("details", "summary", "p", "br", "div", "span", "strong", "em", "b", "i", "ol", "ul", "li", "code", "pre")
    if (details.allElements.any { node ->
            node.tagName() !in allowed || node.attributes().any {
                it.key.startsWith("on", true) || it.key in setOf("style", "hidden", "aria-hidden", "contenteditable")
            }
        }) return null
    return details.text().takeIf { it.isNotBlank() && safePageText(it) }
}

private data class PagePicture(val ref: String, val snapshot: Int, val y: Int, val key: String)

private fun JsonObject.mediaKey(): String = ContentDigest.sha256(Json.encodeToString(listOf(
    text("source"), text("tag"), text("css"), text("alt"), text("reading_source"),
    text("src"), text("src_host"), text("poster"), text("frame_host"), text("background_host"),
)))

internal class ReadPage(
    private val cache: PageReadingCache,
    private val browser: PageBrowser,
    private val video: (suspend (JsonObject) -> JsonObject)? = null,
) {
    suspend fun read(request: PageRequest, device: String, chat: String): JsonObject {
        browser.open(request.url)
        val initial = browser.identity()
        val warnings = linkedSetOf<String>()
        val lines = linkedMapOf<String, PageBlock>()
        val images = mutableListOf<String>()
        var title = ""
        val version = mutableListOf(request.url, initial.url, initial.sessionKey)
        val pictures = linkedMapOf<String, PagePicture>()
        var latestSnapshot: Int? = null
        var foundVideo = false
        var cacheable = device.isNotBlank() && chat.isNotBlank()
        var public = initial.anonymous && listOf(request.url, initial.url).all {
            it.startsWith("https://") && !it.isPrivateNetworkTarget() &&
                !privatePath.containsMatchIn(pageAddress(it).path.orEmpty())
        }

        suspend fun checkPage() {
            currentCoroutineContext().ensureActive()
            if (browser.identity() != initial) throw PageStopped("页面或登录状态已变化，请重新阅读。")
        }
        suspend fun call(method: String, args: JsonObject = buildJsonObject {}): JsonObject {
            checkPage()
            return browser.call(method, args).also { checkPage() }
        }
        suspend fun optional(method: String, args: JsonObject, limitation: String): JsonObject {
            return try {
                call(method, args)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (stop: PageStopped) {
                throw stop
            } catch (_: Exception) {
                checkPage()
                warnings += limitation
                buildJsonObject {}
            }
        }
        suspend fun visuals() = optional("visual_snapshot", buildJsonObject {
            put("max_candidates", 30); put("reading", true)
        }, "未能提取配图。")
        fun add(block: PageBlock, key: String = block.text) {
            if (block.text.isBlank()) return
            if (privatePage.containsMatchIn(block.text) || loginWall.containsMatchIn(block.text)) public = false
            if (!safePageText(block.text)) {
                warnings += "已略过含敏感信息的段落。"
                public = false
            } else lines.putIfAbsent(key, block)
        }

        for (pass in 0..3) {
            val state = optional("wait", buildJsonObject {
                put("until", "semantic_idle"); put("timeout_ms", 3500)
            }, "页面尚未稳定，仅返回已见内容。")
            val stable = state["ok"] == JsonPrimitive(true)
            if (!stable) warnings += "页面尚未稳定，仅返回已见内容。"
            val readable = call("extract", buildJsonObject {
                put("mode", "readable"); put("max_chars", 100_000); put("max_links", 1)
            })
            title = readable.text("title").takeIf(::safePageText).orEmpty()
            val text = readable.text("text")
            val snapshot = optional("extract", buildJsonObject {
                put("mode", "snapshot"); put("visible_only", true); put("max_nodes", 400)
            }, "未能检查页面元素，仅返回可读文字。")
            val nodes = snapshot.objects("nodes")
            if (loginWall.containsMatchIn(title) || loginWall.containsMatchIn(text) ||
                nodes.any { it.text("input_type") == "password" }) {
                if (lines.isEmpty()) return pageFailure("页面需要登录或验证，未交给其他服务。")
                warnings += "遇到登录或验证，仅保留此前已读部分。"
                return pageReport(PageMaterial(title, lines.values.toList(), warnings.toList()), request)
            }
            if (!stable || snapshot.isEmpty() || privatePage.containsMatchIn(text) || privatePage.containsMatchIn(title) ||
                !safePageText(text) || !safePageText(readable.text("title")) || text.isBlank()) public = false
            if (readable["truncated"] == JsonPrimitive(true)) warnings += "正文较长，仅读取了已加载的前段。"
            if (!stable || snapshot.isEmpty()) cacheable = false
            version += ContentDigest.sha256(text)
            val before = lines.size
            val snapshotId = snapshot["snapshot_id"]?.jsonPrimitive?.intOrNull
            val byText = nodes.filter { it.text("tag") in setOf("p","li","pre","blockquote","figcaption","h1","h2","h3","h4","h5","h6") }
                .associateBy { it.text("text").trim() }
            val details = nodes.filter { it.text("tag") == "details" }.take(4)
            val expanded = mutableMapOf<String, String>()
            if (snapshotId != null) for (node in details) {
                val ref = node.text("ref").takeIf(elementId::matches) ?: continue
                val data = optional("get", buildJsonObject {
                    put("target", ref); put("snapshot_id", snapshotId); put("kind", "html"); put("max_chars", 16_384)
                }, "部分正文折叠区无法读取。")
                if (data["ok"] == JsonPrimitive(true) && data["truncated"] != JsonPrimitive(true)) {
                    disclosureText(data.text("value"))?.let { expanded[node.text("text").trim()] = it }
                }
            }
            for (line in text.lineSequence().map(String::trim).filter(String::isNotBlank)) {
                val node = byText[line]
                val tag = node?.text("tag")
                add(PageBlock(expanded[line] ?: line, node?.text("ref")?.takeIf(elementId::matches),
                    heading = tag?.startsWith("h") == true, caption = tag == "figcaption"))
            }
            expanded.values.forEach { add(PageBlock(it)) }
            val scroll = state["scroll"] as? JsonObject
            val y = scroll?.get("y")?.jsonPrimitive?.intOrNull ?: 0
            val max = scroll?.get("max_y")?.jsonPrimitive?.intOrNull ?: 0
            val visual = visuals()
            if (visual["storage_clear"] != JsonPrimitive(true)) public = false
            latestSnapshot = visual["snapshot_id"]?.jsonPrimitive?.intOrNull
            if (latestSnapshot == null) cacheable = false
            val candidates = visual.objects("candidates")
            version += visual["storage_clear"].toString()
            version += visual.text("reading_media")
            version += candidates.map { it.mediaKey() }
            version += nodes.filter { it.text("tag") in setOf("img", "video", "source") }.map { it.mediaKey() }
            foundVideo = foundVideo || candidates.any { it.text("source") == "video" } || nodes.any { it.text("tag") == "video" }
            for (pic in candidates.filter { it.text("source") == "img" }) {
                val ref = pic.text("ref").takeIf(elementId::matches) ?: continue
                val key = pic.mediaKey()
                val caption = pic.text("alt").trim()
                add(PageBlock(if (caption.isBlank()) "配图" else "配图说明 · $caption", ref, caption = true), key)
                val id = latestSnapshot ?: continue
                pictures.putIfAbsent(key, PagePicture(ref, id, y, key))
            }
            val reached = when {
                request.ref != null -> false // Revalidate all material before resolving a previous anchor.
                request.wantsVideo -> foundVideo
                request.wantsImage -> pictures.isNotEmpty()
                request.question != null -> text.contains(request.question, ignoreCase = true)
                else -> false
            }
            if (y >= max || !stable || reached || lines.size == before || pass == 3 || lines.values.sumOf { it.text.length } >= 100_000) {
                if (y < max) warnings += "仅读取了已加载的正文和可见配图。"
                break
            }
            val height = (state["viewport"] as? JsonObject)?.get("h")?.jsonPrimitive?.intOrNull ?: 700
            val scrolled = optional("scroll", buildJsonObject {
                put("by", buildJsonArray { add(0); add(height.coerceIn(200, 2000)) })
            }, "未能继续向下阅读。")
            if (scrolled["ok"] != JsonPrimitive(true)) break
        }
        checkPage()
        // Refs belong to one WebView realm. Bind the old directory to the complete ordered
        // material, then use the corresponding live ref only after a version match.
        val blocks = lines.values.toList()
        version += title
        version += ContentDigest.sha256(Json.encodeToString(blocks.map { it.copy(ref = null) }))
        val owner = PageOwner(device, chat, ContentDigest.sha256(Json.encodeToString(version)))
        val cached = if (cacheable && request.ref != null) cache.get(request.ref, owner) else null
        var reusable = request.ref.takeIf { cached != null }
        val material = cached ?: PageMaterial(title, blocks, warnings.toList())
        val element = request.focus?.removePrefix("element:")
        val picture = when {
            request.focus == null -> pictures.values.firstOrNull()
            !request.focus.startsWith("element:") || (request.ref != null && cached == null) -> null
            else -> {
                val index = material.blocks.indexOfFirst { it.ref == element }
                val current = blocks.getOrNull(index)?.ref
                pictures.values.singleOrNull { it.ref == current }
            }
        }
        val approved = currentCoroutineContext()[ApprovedPageVision.Key] != null
        if (picture != null && public && approved && (request.wantsImage || request.focus != null)) {
            val result = try {
                // A later scroll expires the visual snapshot. Relocate by source, caption and DOM path.
                val target = if (picture.snapshot == latestSnapshot) picture else {
                    val moved = call("scroll", buildJsonObject { put("to", buildJsonObject { put("y", picture.y) }) })
                    val refreshed = if (moved["ok"] == JsonPrimitive(true)) visuals() else buildJsonObject {}
                    val candidate = refreshed.objects("candidates").singleOrNull { it.mediaKey() == picture.key }
                    val id = refreshed["snapshot_id"]?.jsonPrimitive?.intOrNull
                    val ref = candidate?.text("ref")?.takeIf(elementId::matches)
                    if (ref != null && id != null && refreshed["storage_clear"] == JsonPrimitive(true))
                        picture.copy(ref = ref, snapshot = id) else null
                }
                checkPage()
                target?.let { browser.recognize(it.ref, it.snapshot) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (stop: PageStopped) {
                throw stop
            } catch (_: Exception) { null }
            checkPage()
            if (!result.isNullOrBlank() && safePageText(result)) images += result
            else warnings += "未能读出配图，已保留正文和说明。"
        }
        if (request.wantsImage && images.isEmpty()) warnings += "未取得获准读取的可见配图。"
        var media: JsonObject? = null
        if (request.wantsVideo) {
            val link = publicMediaUrl(request.url)
            if (public && foundVideo && video != null && link != null && link == publicMediaUrl(initial.url) &&
                optional("reading_context", buildJsonObject {}, "未能确认页面登录状态。")["storage_clear"] == JsonPrimitive(true)) {
                val args = buildJsonObject {
                    put("url", link)
                    request.question?.let { put("question", it) }
                    request.focus?.takeIf(videoFocus::matches)?.let { put("focus", it) }
                }
                checkPage()
                media = try {
                    video.invoke(args)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (stop: PageStopped) {
                    throw stop
                } catch (_: Exception) { null }
                if (media == null || !safePageText(media.toString())) {
                    media = null
                    warnings += "视频读取失败，已保留页面图文。"
                }
            } else warnings += "无法确认可单独读取的公开视频，已保留页面图文。"
        }
        // The page was checked before handing off. Only the detached material remains here.
        currentCoroutineContext().ensureActive()
        if (cached == null && cacheable &&
            material.blocks.any { !it.heading && !it.caption }) {
            reusable = cache.put(owner, material)
        }
        return pageReport(material.copy(limitations = (material.limitations + warnings).distinct()),
            request, reusable, images, media)
    }
}
