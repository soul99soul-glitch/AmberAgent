package app.amber.feature.cron

import app.amber.core.ai.generative.CronUiContract
import app.amber.core.ai.generative.GenUiStreamReducer
import app.amber.feature.macgateway.CloudDetailTask
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CronUiContractTest {
    private val nodes = """[{"id":"root","type":"Stack","children":["focus","plan"]},{"id":"focus","type":"Text","bind":"/data/focus"},{"id":"plan","type":"Timeline","bind":"/data/events"}]"""
    private val input = """{"nodes":$nodes,"data":{"focus":"休假","events":[{"title":"例会","start_at":"11:00"}]},"fallback":"**今天休假**"}"""
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun reject(raw: String) = assertTrue(runCatching { CronUiContract.arguments(raw, null) }.isFailure)

    @Test fun legacyStoreDefaultsAndRoundTrip() {
        val store = Json.decodeFromString<AgentCronTaskStore>("""{"tasks":[{"id":"t","title":"晨报","prompt":"任务","cronExpression":"30 8 * * *","timezoneId":"UTC","conversationId":"c","enabled":true,"createdAtMs":1,"updatedAtMs":2}]}""")
        val task = store.tasks.single()
        assertNull(task.uiTemplate)
        assertEquals(0, task.uiTemplateRevision)
        assertFalse(task.uiTemplateDisabled)
        val edit = CronUiEdit.parse(obj("""{"ui_template":{"nodes":$nodes}}"""))!!
        val updated = edit.applyTo(task)
        assertEquals(1, updated.uiTemplateRevision)
        assertEquals(updated, Json.decodeFromString<AgentCronTask>(Json.encodeToString(AgentCronTask.serializer(), updated)))
    }

    @Test fun rejectsUnsupportedBeforeGenericRepairAndChecksDataPaths() {
        for (type in listOf("Button","ActionBar","Input","Form","Switch","Toggle","Slider","WebView","Html","Script","Live","Image","MediaImage","Unknown")) {
            reject(input.replace("Text", type))
        }
        for (key in listOf("action","url","script","html","visibleWhen","onClick","taskId")) {
            reject(input.replace("\"type\":\"Text\"", "\"type\":\"Text\",\"$key\":\"x\""))
        }
        reject(input.replace("例会", "<script>test()</script>"))
        reject(input.replace("例会", "file:///private/report"))
        reject(input.replace("/data/focus", "/computed/focus"))
        reject(input.replace("/data/focus", "/data/focus/sub"))
        reject(input.replace("\"focus\":\"休假\"", "\"focus\":{}"))
        reject(input.replace("\"休假\"", "null"))
        reject(input.replace("\"例会\"", "{}"))
        reject(input.replace("\"bind\":\"/data/focus\"", "\"text\":\"昨天\",\"bind\":\"/data/focus\""))
        reject(input.replace("\"focus\",\"plan\"", "\"focus\""))
        reject(input.replace("**今天休假**", " "))
        reject(input.replace("\"nodes\":", "\"nodes\":[],\"nodes\":"))
    }

    @Test fun webLinksSurviveLocalAndCloudValidationButUnsafeContentDoesNot() {
        val linked = input.replace("例会", "http://example.org/a").replace("**今天休假**", "[来源](https://example.org/b)")
        val raw = CronUiContract.arguments(linked, null)
        val surface = GenUiStreamReducer.fromRenderNativeToolInput(raw, "link", "work").snapshot!!
        assertEquals(surface, CronUiContract.decode(surface.toJsonString()))
        for (unsafe in listOf("file://a", "smb://a", "FTP://a", "vbscript:x", "javascript:x",
            "data: image/png", "data:video/mp4", "data: audio/aac", "data:text/plain", "data:application/xml", "data:\\ntext/plain",
            "<script>x</script>", "\u0060\u0060\u0060genui")) {
            reject(linked.replace("http://example.org/a", unsafe))
            assertNull(CronUiContract.decode(surface.toJsonString().replace("https://example.org/b", unsafe)))
        }
    }

    @Test fun hardLimitsForTreeAndBytes() {
        fun chain(n: Int): String {
            val ids = listOf("root") + (1 until n).map { "node$it" }
            return ids.mapIndexed { i, id ->
                if (i == n - 1) """{"id":"$id","type":"Text","bind":"/data/v"}"""
                else """{"id":"$id","type":"Stack","children":["${ids[i+1]}"]}"""
            }.joinToString(",", "[", "]")
        }
        fun tree(n: Int) = """{"nodes":${chain(n)},"data":{"v":1},"fallback":"ok"}"""
        CronUiContract.arguments(tree(8), null)
        reject(tree(9))
        val many = (1..64).joinToString(",") { """{"id":"t$it","type":"Text","bind":"/data/v"}""" }
        val refs = (1..64).joinToString(",") { "\"t$it\"" }
        reject("""{"nodes":[{"id":"root","type":"Stack","children":[$refs]},$many],"data":{"v":1},"fallback":"ok"}""")
        reject(input.replace("休假", "假".repeat(23000)))
        reject(input.replace("\"Timeline\"", "\"Timeline\",\"label\":\"${"字".repeat(11000)}\""))
        assertNull(CronUiContract.decode(" ".repeat(65537)))
    }

    @Test fun fillUsesOnlyFrozenNodesAndFreshValues() {
        val layout = CronUiContract.template(obj("""{"nodes":$nodes}"""), obj(input).getValue("data").jsonObject)
        assertFalse(layout.toString().contains("例会"))
        assertFalse(layout.toString().contains("休假"))
        val today = """{"data":{"focus":"上班","events":[]},"fallback":"今天上班"}"""
        val args = obj(CronUiContract.arguments(today, layout))
        assertEquals(obj(input)["nodes"], args["nodes"])
        assertEquals(obj(today)["data"], args["data"])
        for (bad in listOf(input, today.replace(",\"events\":[]",""), today.replace("[]","1"), today.replace("\"上班\"", "1"))) {
            assertTrue(runCatching { CronUiContract.arguments(bad, layout) }.isFailure)
        }
    }

    @Test fun cloudRecordPreservesMarkdownAndRevalidatesOriginalNodesAndIdentity() {
        val surface = GenUiStreamReducer.fromRenderNativeToolInput(input,"schedule-s","work").snapshot!!
        fun detail(raw: String, state: String = "COMPLETED") = Json.decodeFromString<CloudDetailTask>(
            """{"workItem":{"id":"work","title":"晨报","state":"$state"},"brief":"n","resultMarkdown":"**保留**"$raw}""")
        val data = surface.toJsonString()
        assertEquals(surface, detail(""","uiSnapshot":$data""").validatedSnapshot())
        for (bad in listOf("", ""","uiSnapshot":null""", ""","uiSnapshot":"bad"""", ""","uiSnapshot":[]""",
            ""","uiSnapshot":${data.replace("Text","Button")}""", ""","uiSnapshot":${data.replace("native","live")}""",
            ""","uiSnapshot":${data.replace("work","other")}""", ""","uiSnapshot":${data.replace("例会", "字".repeat(23000))}""")) {
            val task = detail(bad)
            assertEquals("**保留**", task.resultMarkdown)
            assertNull(task.validatedSnapshot())
        }
        for (field in listOf("location", "detail")) {
            val extended = data.replace("\"title\":\"例会\"", "\"title\":\"例会\",\"$field\":\"A101\"")
            assertNotEquals(data, extended)
            val task = detail(""","uiSnapshot":$extended""")
            assertNull(task.validatedSnapshot())
            assertEquals("**保留**", task.resultMarkdown)
        }
        assertNull(detail(""","uiSnapshot":$data""", "FAILED").validatedSnapshot())
        assertNull(detail(""","uiSnapshot":$data,"failure":"failed"""").validatedSnapshot())
    }
}
