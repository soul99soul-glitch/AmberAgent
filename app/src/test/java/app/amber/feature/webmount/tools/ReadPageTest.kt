package app.amber.feature.webmount.tools

import app.amber.ai.core.InputSchema
import app.amber.ai.ui.UIMessagePart
import app.amber.core.model.MainAgentToolProfile
import app.amber.feature.runtime.ExecutionPolicy
import app.amber.feature.runtime.ExecutionPolicyGate
import app.amber.feature.runtime.TurnTaintPolicy
import app.amber.feature.tools.ToolProfileFilter
import app.amber.feature.tools.invocationPolicy
import app.amber.feature.webmount.profile.SiteProfile
import app.amber.feature.webmount.usersites.AuthKind
import app.amber.feature.webmount.usersites.UserSite
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ReadPageTest {
    private val url = "https://www.bilibili.com/video/BV1001"
    private var now = 1L
    private val cache = PageReadingCache { now }
    private val calls = mutableListOf<String>()
    private var article = "简介\n第一段\n展开正文\n演示\n第二段"
    private var extra = ""
    private var folded = "折叠内容"
    private var caption = "示意图"
    private var source = "https://img.example.org/first"
    private var finalUrl: String? = null
    private var imageRef = "wm-5"
    private var multipleImages = false
    private var anonymous = true
    private var storageClear: Boolean? = true
    private var approved = true
    private var mediaVersion = "v1"
    private var session = "owner"
    private var location = url
    private var scroll = 0
    private var images = 0
    private var vision: String? = "图中有三个圆"
    private val video = mutableListOf<JsonObject>()
    private var media = """{"ok":false,"limitations":["没有字幕"]}"""
    private var redirect = false
    private var stable = true
    private var failVisualSnapshot = false
    private val host = object : PageBrowser {
        override suspend fun open(url: String) {
            calls += "open"
            location = finalUrl ?: url
            scroll = 0
        }
        override suspend fun identity() = PageIdentity(location, session, anonymous)
        override suspend fun recognize(ref: String, snapshot: Int): String? {
            images++
            assertEquals(imageRef, ref)
            assertEquals(5, snapshot)
            return vision ?: error("visual unavailable")
        }
        override suspend fun call(method: String, args: JsonObject): JsonObject {
            calls += method
            return when (method) {
                "wait" -> buildJsonObject {
                    if (redirect) location = "https://other.example/"
                    put("ok", stable)
                    put("scroll", buildJsonObject { put("y", scroll); put("max_y", if (extra.isEmpty()) 0 else 5000) })
                }
                "extract" -> if (args["mode"] == JsonPrimitive("readable")) buildJsonObject {
                    put("title", "Cookie 教程")
                    put("text", article + if (scroll == 0) "" else "\n$extra")
                } else Json.parseToJsonElement("""{"snapshot_id":4,"nodes":[
                    {"tag":"h1","text":"简介","ref":"wm-1"},{"tag":"p","text":"第一段","ref":"wm-2"},
                    {"tag":"details","text":"展开正文","ref":"wm-3"},{"tag":"h2","text":"演示","ref":"wm-4"},
                    {"tag":"video","ref":"wm-6"}]}""").jsonObject
                "get" -> buildJsonObject {
                    assertEquals(JsonPrimitive("wm-3"), args["target"])
                    put("ok", true); put("value", "<details><summary>展开正文</summary><p>$folded</p></details>")
                }
                "scroll" -> buildJsonObject {
                    scroll = args["to"]?.jsonObject?.getValue("y")?.jsonPrimitive?.int ?: scroll + 1
                    put("ok", true)
                }
                "reading_context" -> buildJsonObject { storageClear?.let { put("storage_clear", it) } }
                "visual_snapshot" -> {
                    if (failVisualSnapshot) error("cannot list images")
                    assertEquals(JsonPrimitive(true), args["reading"])
                    buildJsonObject {
                        put("snapshot_id", 5 + scroll)
                        storageClear?.let { put("storage_clear", it) }
                        put("reading_media", mediaVersion)
                        put("candidates", buildJsonArray {
                            if (multipleImages) add(buildJsonObject {
                                put("source", "img"); put("ref", "wm-7")
                                put("alt", caption); put("reading_source", "different")
                            })
                            if (scroll == 0) add(buildJsonObject {
                                put("source", "img"); put("ref", imageRef)
                                put("alt", caption); put("reading_source", source)
                            })
                        })
                    }
                }
                else -> error("unexpected bridge operation")
            }
        }
    }
    private var chat = "home"
    private var device = "phone"
    private val tool = pageTool { req ->
        ReadPage(cache, host) { args ->
            video += args
            // A remote read must not need the WebView after dispatch.
            location = "about:blank"
            Json.parseToJsonElement(media).jsonObject
        }.read(req, device, chat)
    }

    private suspend fun read(question: String? = null, focus: String? = null, ref: String? = null,
                             address: String = url): JsonObject {
        val input = buildJsonObject {
            put("url", address)
            question?.let { put("question", it) }
            focus?.let { put("focus", it) }
            ref?.let { put("source_ref", it) }
        }
        val parts = if (approved) withContext(ApprovedPageVision) { tool.execute(input) } else tool.execute(input)
        val output = (parts.single() as UIMessagePart.Text).text
        assertTrue(output.encodeToByteArray().size <= if (focus == null) 10_240 else 49_152)
        assertFalse(output.contains("base64"))
        return Json.parseToJsonElement(output).jsonObject
    }
    private fun JsonObject.value(name: String) = getValue(name).jsonPrimitive.content
    private fun JsonObject.hasImage() = JsonPrimitive("images") in getValue("evidence").jsonArray

    @Test fun webReadProfileIncludesReadPage() {
        assertEquals(listOf(tool), ToolProfileFilter.filter(listOf(tool), MainAgentToolProfile.WEB_READ).tools)
        assertTrue(ToolProfileFilter.filter(listOf(tool), MainAgentToolProfile.MINIMAL).tools.isEmpty())
    }

    @Test fun revalidatesScrolledAndExpandedBodyCaptionsAndMediaBeforeReuse() = runBlocking {
        extra = "原来下文"
        val first = read().value("source_ref")
        extra = "更新下文"
        val changed = read(ref = first)
        assertNotEquals(first, changed.value("source_ref"))
        assertTrue(changed.value("excerpt").contains(extra))
        assertFalse(changed.value("excerpt").contains("原来下文"))
        folded = "新的折叠正文"
        val expanded = read(ref = changed.value("source_ref"))
        assertNotEquals(changed.value("source_ref"), expanded.value("source_ref"))
        assertTrue(expanded.value("excerpt").contains(folded))
        caption = "新图注"
        val newCaption = read(ref = expanded.value("source_ref"))
        assertNotEquals(expanded.value("source_ref"), newCaption.value("source_ref"))
        source = "https://img.example.org/second"
        val drift = read("看图", "element:wm-5", newCaption.value("source_ref"))
        assertNotEquals(newCaption.value("source_ref"), drift.value("source_ref"))
        assertEquals("false", drift.value("ok"))
        assertFalse(drift.toString().contains("img.example.org"))
        assertEquals(0, images)
    }

    @Test fun imageFocusResolvesNewRealmOnlyAfterSourceValidation() = runBlocking {
        imageRef = "wmref_old_2_1"
        val first = read()
        val ref = first.value("source_ref")
        imageRef = "wmref_new_2_1"
        val focused = read("读图", "element:wmref_old_2_1", ref)
        assertTrue(focused.hasImage())
        assertEquals(ref, focused.value("source_ref"))
        assertTrue(focused.value("excerpt").contains("三个圆"))
        assertFalse(read("读图", "element:wm-2", ref).hasImage())
        assertFalse(read("读图", "element:wmref_unknown_2_1", ref).hasImage())
        assertEquals(1, images)
    }

    @Test fun approvedImageAnchorRechecksOnlySecondOfTwoIdenticallyCaptionedPictures() = runBlocking {
        multipleImages = true
        extra = "后续段落"
        val ref = read().value("source_ref")
        val page = read("视频旁边的图片是什么", focus = "element:wm-5", ref = ref)
        assertTrue(page.hasImage())
        assertEquals(1, images)
        assertEquals(0, scroll)
        assertTrue(video.isEmpty())
    }

    @Test fun canonicalPublicMediaKeepsOnlyIdentityAndLocation() = runBlocking {
        finalUrl = "https://m.bilibili.com/video/BV1001/?p=2&from=mobile"
        read("视频", address = "$url/?p=2&spm_id_from=123")
        assertEquals(JsonPrimitive("$url?p=2"), video.single()["url"])
        finalUrl = null
        read("视频", address = "https://www.youtube.com/watch?feature=share&v=abc_def&t=90s")
        assertEquals(JsonPrimitive("https://www.youtube.com/watch?v=abc_def&t=90s"), video.last()["url"])
        finalUrl = "https://m.bilibili.com/video/BV9999/"
        read("视频", address = url)
        finalUrl = null
        read("视频", address = "$url?auth_key%253Dsecret")
        assertEquals(2, video.size)
    }

    @Test fun timeFocusRequiresActualVideoEvidenceAndPreservesPage() = runBlocking {
        val failed = read(focus = "time:30-60")
        assertEquals("false", failed.value("ok"))
        assertTrue(failed.value("excerpt").contains("第二段"))
        assertTrue(failed["outline"]!!.jsonArray.isNotEmpty())
        assertTrue(failed["limitations"].toString().contains("没有字幕"))
        media = """{"ok":true,"excerpt":"仅标题","evidence":["metadata"]}"""
        assertEquals("false", read(focus = "time:30-60").value("ok"))
        assertEquals("true", read("视频").value("ok"))
    }

    @Test fun guestCookieExceptionsStayWithTheirOwnSiteAndProfile() {
        val site = UserSite("bilibili", "B站", "https://passport.bilibili.com/login",
            AuthKind.COOKIE, loginCookieName = "SESSDATA", nativeAdapterId = "bilibili")
        val profileFile = listOf(File("src/main/assets"), File("app/src/main/assets"))
            .map { File(it, "webmount/profiles/bilibili.json") }.first { it.isFile }
        val origins = Json.parseToJsonElement(profileFile.readText()).jsonObject["origins"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        val profile = SiteProfile("bilibili", "B站", origins = origins)
        assertTrue(site.permitsReadingOrigin(url, profile))
        assertTrue(site.permitsReadingOrigin("https://m.bilibili.com/video/BV1001", profile))
        assertFalse(site.permitsReadingOrigin("https://m.bilibili.com.fake.org/video/BV1001", profile))
        assertFalse(site.permitsReadingOrigin(url, profile.copy(id = "unrelated")))
        assertTrue(site.isGuestPage(url, setOf("buvid3"), "SESSDATA"))
        for (name in listOf("SESSDATA", "unknown", "sessionid", "YSC")) {
            assertFalse(site.isGuestPage(url, setOf("buvid3", name), null))
        }
        assertFalse(site.isGuestPage(url, setOf("buvid3"), "buvid3"))
        assertFalse(site.isGuestPage("https://www.bilibili.com/private", emptySet(), null))
        assertFalse(site.copy(authKind = AuthKind.OAUTH).isGuestPage(url, emptySet(), null))
        val yt = UserSite("yt", "YouTube", "https://www.youtube.com", AuthKind.COOKIE)
        val watch = "https://www.youtube.com/watch?v=abcd"
        assertTrue(yt.isGuestPage(watch, setOf("YSC", "PREF"), null))
        assertFalse(yt.isGuestPage(watch, setOf("YSC", "SID"), null))
    }

    @Test fun privateStorageAndUnknownStateKeepTextAndDisableBothExports() = runBlocking {
        for (state in listOf(false, null)) {
            storageClear = state
            val result = read("看图和视频")
            assertTrue(result.value("excerpt").contains("第二段"))
            assertFalse(result.hasImage())
        }
        storageClear = true
        folded = "仅本机可见"
        read("看图和视频")
        folded = "折叠内容"
        read("读图", address = "https://example.org/private/inbox")
        approved = false
        assertFalse(read("看图").hasImage())
        assertEquals(0, images)
        assertTrue(video.isEmpty())
    }

    @Test fun changedVideoSourceInvalidatesSameTitleAndBody() = runBlocking {
        val ref = read().value("source_ref")
        mediaVersion = "v2"
        val result = read(focus = "chapter:2", ref = ref)
        assertEquals("false", result.value("ok"))
        assertNotEquals(ref, result.value("source_ref"))
    }

    @Test fun declarationAndPermissionsAreBoundToActualInput() = runBlocking {
        val schema = tool.parameters() as InputSchema.Obj
        assertEquals("read_page", tool.name)
        assertEquals(listOf("url"), schema.required)
        assertEquals(setOf("url", "question", "focus", "source_ref"), schema.properties.keys)
        assertEquals(false, schema.additionalProperties)
        assertTrue(TurnTaintPolicy.isUntrustedIngestionTool(tool.name))
        assertFalse(tool.invocationPolicy("""{"url":"$url"}""").mandatoryApproval)
        assertTrue(tool.invocationPolicy("""{"url":"$url","question":"读图"}""").mandatoryApproval)
        assertNotNull(ExecutionPolicyGate.denialReason(tool.name, """{"url":"$url"}""", ExecutionPolicy(allowedDomains = emptyList()), Json))
        for (key in listOf("selector", "headers", "cookie", "script", "reader", "click", "_webmount_run_id")) {
            val output = tool.execute(buildJsonObject { put("url", url); put(key, "injected") })
            assertTrue((output.single() as UIMessagePart.Text).text.contains("\"ok\":false"))
        }
        assertTrue(calls.isEmpty())
    }

    @Test fun readsInOrderExpandsWithoutClicksAndStopsOnNoNewText() = runBlocking {
        extra = "后续段落"
        val page = read()
        assertEquals("true", page.value("ok"))
        val text = page.value("excerpt")
        assertTrue(text.indexOf("折叠内容") in 1 until text.indexOf("第二段"))
        assertEquals(1, Regex("第一段").findAll(text).count())
        assertTrue(text.contains("后续段落"))
        assertTrue(text.contains("配图说明"))
        assertEquals(2, scroll)
        assertFalse(page.hasImage())
        assertEquals(0, images)
        assertTrue(video.isEmpty())
        assertFalse(page.toString().contains("page:"))
        assertFalse(calls.contains("click"))
        assertNull(disclosureText("<details><summary>更多</summary><button>提交</button></details>"))
        assertNull(disclosureText("<details ontoggle='x()'><summary>展开</summary><p>恶意</p></details>"))
    }

    @Test fun onlySuccessfulVisualReadCounts() = runBlocking {
        assertTrue(read("配图是什么").hasImage())
        vision = null
        val degraded = read("看图")
        assertFalse(degraded.hasImage())
        assertTrue(degraded.value("excerpt").contains("第二段"))
        assertTrue(degraded["limitations"]!!.jsonArray.isNotEmpty())
    }

    @Test fun visualCandidateFailureStillReturnsReadableText() = runBlocking {
        failVisualSnapshot = true
        val result = read("读图")
        assertTrue(result.value("excerpt").contains("第二段"))
        assertTrue(result["limitations"].toString().contains("未能提取配图"))
        assertFalse(result.hasImage())
        assertEquals(0, images)
    }

    @Test fun changedPageDoesNotRetargetOldChapterOrElement() = runBlocking {
        val ref = read().value("source_ref")
        article = "简介\n第一段\n演示\n同序号的新章节"
        for (focus in listOf("chapter:2", "element:wm-2")) {
            val changed = read(focus = focus, ref = ref)
            assertEquals("false", changed.value("ok"))
            assertEquals("", changed.value("excerpt"))
            assertTrue(changed.getValue("outline").jsonArray.isNotEmpty())
            assertNotEquals(ref, changed.value("source_ref"))
        }
    }

    @Test fun focusResolvesOnlySnapshotAnchors() = runBlocking {
        val page = read()
        val ref = page.value("source_ref")
        assertEquals(4, UUID.fromString(ref).version())
        val chapter = read(focus = "chapter:2", ref = ref)
        assertEquals(ref, chapter.value("source_ref"))
        assertTrue(chapter.value("excerpt").contains("第二段"))
        assertFalse(chapter.value("excerpt").contains("第一段"))
        assertEquals("第一段", read(focus = "element:wm-2", ref = ref).value("excerpt"))
        assertEquals("false", read(focus = "element:wm-404", ref = ref).value("ok"))
        assertEquals("false", read(focus = "element:#button", ref = ref).value("ok"))
        // Each new document must revalidate the disclosure before reusing its anchors.
        assertEquals(4, calls.count { it == "get" })
    }

    @Test fun cacheRevalidatesOriginSessionDeviceChatAndTtl() = runBlocking {
        val ref = read().value("source_ref")
        chat = "other"
        assertNotEquals(ref, read(ref = ref).value("source_ref"))
        chat = "home"
        device = "tablet"
        assertNotEquals(ref, read(ref = ref).value("source_ref"))
        device = "phone"
        assertNotEquals(ref, read(ref = ref, address = "$url?q=1").value("source_ref"))
        session = "signed-out"
        assertNotEquals(ref, read(ref = ref).value("source_ref"))
        session = "owner"
        now += 30 * 60_000
        val opens = calls.count { it == "open" }
        assertNotEquals(ref, read(ref = ref).value("source_ref"))
        assertEquals(opens + 1, calls.count { it == "open" })
    }

    @Test fun lruLimitsAndOversizeItems() {
        val owner = PageOwner("phone", "home", "key")
        val sample = PageMaterial("标题", listOf(PageBlock("text")), emptyList())
        val refs = List(32) { cache.put(owner, sample)!! }
        assertEquals(sample, cache.get(refs.first(), owner))
        cache.put(owner, sample)
        assertNull(cache.get(refs[1], owner))
        assertEquals(sample, cache.get(refs.first(), owner))
        assertNull(cache.put(owner, sample.copy(blocks = listOf(PageBlock("大".repeat(5_600_000))))))
    }

    @Test fun loginPrivateRedirectAndCredentialMaterialNeverLeaveDevice() = runBlocking {
        val ref = read().value("source_ref")
        article = "请先登录"
        assertEquals("false", read("看图和视频", ref = ref).value("ok"))
        article = "已读正文\nAuthorization: Bearer secret"
        assertFalse(read("看图和视频").toString().contains("secret"))
        article = "私密帖子"
        read("看图和视频")
        anonymous = false
        article = "普通正文"
        read("看图和视频")
        anonymous = true
        redirect = true
        assertEquals("false", read("看图和视频").value("ok"))
        assertEquals(0, images)
        assertTrue(video.isEmpty())
        val before = calls.size
        for (bad in listOf("$url?access%5Ftoken%3Dsecret", "https://a:b@example.org/", "https://example.org/login")) {
            assertEquals("false", read(address = bad).value("ok"))
        }
        assertEquals(before, calls.size)
    }

    @Test fun mixedPageUsesOnlyPublicOriginalUrlAndKeepsPageHandle() = runBlocking {
        val failed = read("请读图和视频")
        assertTrue(failed.hasImage())
        assertTrue(failed.value("excerpt").contains("第一段"))
        assertTrue(failed["limitations"].toString().contains("没有字幕"))
        val ref = failed.value("source_ref")
        assertEquals(setOf("url","question"), video.single().keys)
        media = """{"ok":true,"excerpt":"演示视频","source_ref":"foreign","evidence":["subtitles"]}"""
        val focused = read(focus = "time:120-180", ref = ref)
        assertEquals(ref, focused.value("source_ref"))
        assertTrue(focused.value("excerpt").contains("演示视频"))
        assertEquals(JsonPrimitive("time:120-180"), video.last()["focus"])
        assertFalse(focused.toString().contains("foreign"))
        read("视频", address = "https://example.org/post")
        assertEquals(2, video.size)
    }

    @Test fun escapedUnicodeBudgetsAndTailEvidence() = runBlocking {
        article += "\n" + "长文🌕\"\\".repeat(7000) + "\n尾部命中"
        val first = read("尾部命中")
        assertTrue(first.value("excerpt").contains("尾部命中"))
        val focused = read(focus = "chapter:2", ref = first.value("source_ref"))
        assertTrue(focused.toString().encodeToByteArray().size > 12_288)
        assertFalse(focused.toString().contains('�'))
        assertTrue(focused["limitations"]!!.jsonArray.isNotEmpty())
    }

    @Test fun unstablePageKeepsTextAndSkipsRemoteCalls() = runBlocking {
        stable = false
        val page = read("看图和视频")
        assertTrue(page.value("excerpt").contains("第一段"))
        assertTrue(page["limitations"].toString().contains("稳定"))
        assertEquals(0, images)
        assertTrue(video.isEmpty())
    }
}
