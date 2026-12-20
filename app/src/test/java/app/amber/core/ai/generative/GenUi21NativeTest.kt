package app.amber.core.ai.generative

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.ui.components.message.GenUiDraftStore
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GenUi21NativeTest {
    private val engine = GenUiFormulaEngine
    private val data = Json.parseToJsonElement("""{"price":8,"qty":3,"discount":0.25,"plan":"pro","nums":[1,2,6]}""").jsonObject

    @Test fun syntaxPrecedenceLogicAndTopologicalUpdates() {
        val formulas = mapOf(
            "ratio" to "round(percent(cost, 72), 1)",
            "cost" to "/data/price * /data/qty * (1 - /data/discount)",
            "logic" to "plan == 'pro' && qty >= 2 && !(price < 2)",
            "more" to "qty > 0 && qty <= 3 || plan != \"pro\"",
            "mean" to "avg(nums) + avg(2,4)",
            "total" to "sum(nums) + sum(-1,2)",
            "limit" to "clamp(price * qty, 0, 17)",
            "zero" to "percent(9,0)",
            "bad" to "unknown(1)",
            "ambiguous" to "price",
            "literal" to "'pro'",
        ).mapValues { JsonPrimitive(it.value) }
        val first = engine.evaluate(data, formulas)
        assertEquals(22, GenUiNativeContract.ALLOWED_FORMULA_FUNCTIONS.size)
        assertEquals(setOf("bad"), first.errors.keys)
        assertEquals(listOf("25", "18", "true", "true", "6", "10", "17", "0", "8", "pro"),
            formulas.keys.filterNot { it == "bad" }.map { first.values.getValue(it).jsonPrimitive.content })
        val changed = engine.evaluate(data + ("qty" to JsonPrimitive(2)), formulas, first.values, first.errors, setOf("qty"))
        assertEquals("16.7", changed.values["ratio"].toString())
        assertFalse("total" in changed.affectedComputedKeys)
        assertTrue(engine.evaluate(data, formulas + ("price" to JsonPrimitive(7))).errors.containsKey("ambiguous"))
        assertNull(GenUiExpression("(".repeat(9000), emptySet(), emptySet()).parse())
    }

    @Test fun diagnosticsAndVisibleReceiptsSurviveRoundTrip() {
        val input = """{"fallback":"行程","initialHeight":"bad","aspectRatio":20,"nodes":[
          {"id":"root","type":"Grid","columns":9,"tone":"#ffeeaa","icon":"outside","children":["bad","p","a","chart","media","note","chips","badges"]},
          {"id":"bad","type":"Slider","bind":"/data/x","min":5,"max":2},
          {"id":"p","type":"Progress","bind":"/computed/failed","style":"ring","visibleWhen":"("},
          {"id":"a","type":"Accordion","title":"详细","children":["x"]},
          {"id":"x","type":"Stepper","min":0,"max":10,"bind":"/data/x","visibleWhen":"plan == 'pro'","disabledWhen":"x >= 5"},
          {"id":"chart","type":"ChartBasic","kind":"bad","bind":"/data/chart"},
          {"id":"media","type":"MediaImage","mediaRef":"file:///tmp/private","caption":"照片"},
          {"id":"note","type":"Callout","text":"提示","tone":"positive","icon":"check"},
          {"id":"chips","type":"FilterChips","bind":"/data/plan","options":[{"id":"pro","label":"进阶"}]},
          {"id":"badges","type":"BadgeRow","items":[{"label":"A","tone":"positive"}]}
        ],"data":{"x":2,"plan":"pro","chart":[{"x":"A","y":1}]},"computed":{"failed":"qty +","days":"x * 2"}}"""
        val out = GenUiStreamReducer.fromRenderNativeToolInput(input, "s")
        val snapshot = requireNotNull(out.snapshot)
        assertEquals(23, GenUiCatalog.supportedRenderKeys().size)
        assertTrue(out.diagnostics.codes.containsAll(listOf("defaulted_tone", "defaulted_icon", "defaulted_kind",
            "clamped_grid_columns", "defaulted_initialHeight", "defaulted_aspectRatio", "defaulted_visibleWhen", "pruned_invalid_node")))
        assertFalse("bad" in snapshot.nodes)
        assertEquals("bar", snapshot.nodes.getValue("chart")["kind"]?.jsonPrimitive?.content)
        assertNull(snapshot.nodes.getValue("media")["mediaRef"])
        assertEquals(snapshot, GenUiAndroidRuntime.decodeValidatedSurface(snapshot.toJsonString()).snapshot)
        assertEquals("暂无法计算", engine.evaluate(snapshot.data, snapshot.computed).errors["failed"])
        fun keys(open: Boolean, x: Int, plan: String) = GenUiAndroidRuntime.collectVisibleEditableDataKeys(
            GenUiAndroidRuntime.visibleSnapshot(snapshot, snapshot.data + mapOf("x" to JsonPrimitive(x), "plan" to JsonPrimitive(plan)),
                emptyMap(), mapOf("a" to open)))
        assertEquals(setOf("plan"), keys(false, 2, "pro"))
        assertEquals(setOf("plan"), keys(true, 5, "pro"))
        assertEquals(setOf("plan"), keys(true, 2, "basic"))
        assertEquals(setOf("plan", "x"), keys(true, 2, "pro"))
    }

    @Test fun progressiveFencesAndToolPrefixesRetainIdentityAndDraft() {
        val preview = GenUiStreamingPreview(fences = true, tools = false)
        val first = """```genui
{"op":"open","mode":"native","v":2,"fallback":"摘要"}
{"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Card","children":["one","two"]}},{"op":"add","path":"/nodes/one","value":{"type":"Text","text":"甲"}}]}
"""
        val msg = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(first)))
        fun show(m: UIMessage) = requireNotNull(GenUiSurfaceSnapshot.fromJsonString(preview.project(listOf(m)).single().nativePreviewJson!!))
        val early = show(msg)
        assertEquals("""["one"]""", early.nodes.getValue("root")["children"].toString())
        val rest = """{"op":"patch","ops":[{"op":"add","path":"/nodes/two","value":{"type":"Text","text":"乙"}}]}
{"op":"seal"}
```"""
        val final = show(msg.copy(parts = listOf(UIMessagePart.Text(first + rest))))
        assertEquals("""["one","two"]""", final.nodes.getValue("root")["children"].toString())
        assertEquals(early.surfaceId, final.surfaceId)
        val tool = GenUiStreamingPreview(false, true)
        val prefix = """{"nodes":[{"id":"root","type":"Card","children":["s"]},{"id":"s","type":"Stepper","min":1,"max":10,"bind":"/data/x"}],"data":{"x":2},"fallback":"未"""
        fun project(input: String): GenUiSurfaceSnapshot {
            val part = UIMessagePart.Tool("t", "render_native_ui", input)
            val result = tool.project(listOf(msg.copy(parts = listOf(part)))).single()
            return requireNotNull(GenUiSurfaceSnapshot.fromJsonString(result.nativePreviewJson!!))
        }
        val open = project(prefix)
        val key = "${msg.id}|${open.surfaceId}|1"
        val draft = GenUiDraftStore.obtain(key)
        draft.overrides["x"] = JsonPrimitive(6)
        draft.expanded["details"] = true
        val late = project(prefix.replace("\"x\":2", "\"x\":4") + "完\"}")
        assertEquals("native_t", late.surfaceId)
        assertEquals(JsonPrimitive(6), draft.merge(late.data)["x"])
        assertTrue(GenUiDraftStore.obtain(key).expanded.getValue("details"))
        GenUiDraftStore.reset(key)
        assertEquals(JsonPrimitive(4), draft.merge(late.data)["x"])
    }
}
