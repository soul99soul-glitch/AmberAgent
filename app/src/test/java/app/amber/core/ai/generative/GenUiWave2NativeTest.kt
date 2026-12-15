package app.amber.core.ai.generative

import app.amber.ai.core.MessageRole
import app.amber.ai.ui.UIMessage
import app.amber.ai.ui.UIMessagePart
import app.amber.core.settings.GenerativeUiSetting
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GenUiWave2NativeTest {

    private val contractVectorJson = """
        {"fallback":"两晚住宿加交通餐饮共 1820 元","nodes":[{"id":"root","type":"Card","children":["room","sum","go"]},{"id":"room","type":"Slider","label":"每晚","bind":"/data/room","min":240,"max":760,"step":20},{"id":"sum","type":"Metric","label":"合计","bind":"/computed/total","unit":"元"},{"id":"go","type":"ActionBar","action":"submit","label":"确认","fields":["room"]}],"data":{"room":420},"computed":{"total":{"fn":"add","args":[980,{"fn":"mul","args":[2,{"ref":"/data/room"}]}]}}}
    """.trimIndent()

    @Test
    fun receiptOmitsInputsAndDerivedValuesFromInactiveTab() {
        val input = """
            {"fallback":"预算","nodes":[
                {"id":"root","type":"Card","children":["choices","sum","go"]},
                {"id":"choices","type":"Tabs","tabs":[
                    {"id":"hotel","label":"住宿","child":"room"},
                    {"id":"travel","label":"交通","child":"flight"}]},
                {"id":"room","type":"Slider","bind":"/data/room","min":240,"max":760},
                {"id":"flight","type":"Slider","bind":"/data/flight","min":100,"max":1000},
                {"id":"sum","type":"Metric","bind":"/computed/total"},
                {"id":"go","type":"ActionBar","action":"submit","label":"确认","fields":["room","flight"]}
            ],"data":{"room":420,"flight":500},"computed":{"total":{"fn":"add","args":[
                {"ref":"/data/room"},{"ref":"/data/flight"}]}}}
        """.trimIndent()
        val snapshot = requireNotNull(GenUiStreamReducer.fromRenderNativeToolInput(
            toolInputJson = input, surfaceId = "native_tabs",
        ).snapshot)
        val visible = GenUiAndroidRuntime.visibleSnapshot(snapshot, snapshot.data, mapOf("choices" to "travel"))
        val submission = requireNotNull(GenUiAndroidRuntime.buildEventSubmission(
            snapshot = visible, draftData = snapshot.data,
            evalResult = GenUiFormulaEngine.evaluate(snapshot.data, snapshot.computed),
            action = "submit", actionLabel = "确认", fields = listOf("room", "flight"), eventId = "evt_1",
        ))
        assertEquals(setOf("flight"), submission.receipt.values.keys)
        assertTrue(submission.receipt.derived.isEmpty())
    }

    @Test
    fun receiptRequiresSelectedSourceVersionAndDeduplicatesAfterSource() {
        val source = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        val snapshot = requireNotNull(GenUiStreamReducer.fromRenderNativeToolInput(
            toolInputJson = contractVectorJson,
            surfaceId = "native_call",
            sourceMessageId = source.id.toString(),
        ).snapshot)
        val message = source.copy(parts = listOf(GenUiAndroidRuntime.mergeTextMetadata(
            UIMessagePart.Text(snapshot.fallback), GenUiNativeContract.SURFACE_METADATA_KEY, snapshot.toJsonString(),
        )))
        val receipt = GenUiEventReceipt(
            eventId = "event_1", surfaceId = snapshot.surfaceId, revision = snapshot.revision,
            sourceMessageId = snapshot.sourceMessageId, action = "submit",
        )
        val prior = UIMessage(role = MessageRole.USER, parts = listOf(GenUiAndroidRuntime.mergeTextMetadata(
            UIMessagePart.Text("确认"), GenUiNativeContract.EVENT_METADATA_KEY, receipt.toJsonString(),
        )))
        assertTrue(GenUiAndroidRuntime.canSubmitEvent(receipt, listOf(prior, message)))
        assertFalse(GenUiAndroidRuntime.canSubmitEvent(receipt, listOf(source)))
        assertFalse(GenUiAndroidRuntime.canSubmitEvent(receipt.copy(revision = 2), listOf(message)))
        assertFalse(GenUiAndroidRuntime.canSubmitEvent(receipt.copy(action = "ask"), listOf(message)))
        assertFalse(GenUiAndroidRuntime.canSubmitEvent(receipt.copy(eventId = "event_2"), listOf(message, prior)))
    }

    @Test
    fun contractGoldenVectorEvaluatesAndRecomputes420To500() {
        val outcome = GenUiStreamReducer.fromRenderNativeToolInput(
            toolInputJson = contractVectorJson,
            surfaceId = "native_call_1",
            sourceMessageId = "msg-1",
            sourceToolCallId = "call_1",
        )
        assertTrue(outcome.valid)
        val snap = requireNotNull(outcome.snapshot)
        assertEquals(1820, GenUiFormulaEngine.evaluate(snap.data, snap.computed).values["total"]?.jsonPrimitive?.intOrNull)

        val updatedData = snap.data + ("room" to JsonPrimitive(500))
        val recomputed = GenUiFormulaEngine.evaluate(
            data = updatedData,
            computed = snap.computed,
            changedDataKeys = setOf("room"),
        )
        assertEquals(1980, recomputed.values["total"]?.jsonPrimitive?.intOrNull)
        assertEquals(listOf("total"), recomputed.affectedComputedKeys)
    }

    @Test
    fun autoFixesReadOnlyDataBindToComputedAndRejectsMissingBindWithActionableDetail() {
        val wrongPrefix = contractVectorJson.replace("\"/computed/total\"", "\"/data/total\"")
        val fixed = GenUiStreamReducer.fromRenderNativeToolInput(
            toolInputJson = wrongPrefix,
            surfaceId = "native_fix",
        )
        assertTrue(fixed.valid)
        assertEquals("/computed/total", fixed.snapshot!!.nodes["sum"]!!["bind"]?.jsonPrimitive?.content)
        assertTrue(fixed.diagnostics.fixCount > 0)

        val missingRef = contractVectorJson.replace("\"/computed/total\"", "\"/data/missing\"")
        val failed = GenUiStreamReducer.fromRenderNativeToolInput(
            toolInputJson = missingRef,
            surfaceId = "native_missing",
        )
        assertFalse(failed.valid)
        assertTrue("missing_bound_reference" in failed.diagnostics.codes)
        assertTrue(failed.diagnostics.detail?.contains("nodes.sum.bind (\"/data/missing\")") == true)
        assertTrue(failed.diagnostics.detail?.contains("/computed/<key>") == true)
    }

    @Test
    fun rejectsAmbiguousBareKeyAndEditableBoundToComputed() {
        val ambiguous = """
            {"fallback":"模糊绑定","nodes":[{"id":"root","type":"Card","children":["m"]},{"id":"m","type":"Metric","label":"值","bind":"total"}],"data":{"total":10},"computed":{"total":{"fn":"add","args":[1,2]}}}
        """.trimIndent()
        val ambiguousOutcome = GenUiStreamReducer.fromRenderNativeToolInput(ambiguous, "native_amb")
        assertFalse(ambiguousOutcome.valid)
        assertTrue("ambiguous_bound_reference" in ambiguousOutcome.diagnostics.codes)

        val editableComputed = """
            {"fallback":"禁止编辑公式","nodes":[{"id":"root","type":"Card","children":["s"]},{"id":"s","type":"Slider","label":"值","bind":"/computed/total","min":0,"max":100}],"data":{"x":10},"computed":{"total":{"fn":"add","args":[{"ref":"/data/x"},5]}}}
        """.trimIndent()
        val editOutcome = GenUiStreamReducer.fromRenderNativeToolInput(editableComputed, "native_edit")
        assertFalse(editOutcome.valid)
        assertTrue("invalid_bind_path" in editOutcome.diagnostics.codes)
    }

    @Test
    fun formulaDivideByZeroBlocksSubmissionAndCyclesAreRejected() {
        val divZeroJson = """
            {"fallback":"除零测试","nodes":[{"id":"root","type":"Card","children":["d","m","go"]},{"id":"d","type":"Slider","label":"分母","bind":"/data/denom","min":0,"max":10,"step":1},{"id":"m","type":"Metric","label":"商","bind":"/computed/ratio"},{"id":"go","type":"ActionBar","action":"submit","label":"确认","fields":["denom"]}],"data":{"denom":0},"computed":{"ratio":{"fn":"div","args":[100,{"ref":"/data/denom"}]}}}
        """.trimIndent()
        val snap = requireNotNull(GenUiStreamReducer.fromRenderNativeToolInput(divZeroJson, "native_div").snapshot)
        val eval = GenUiFormulaEngine.evaluate(snap.data, snap.computed)
        assertTrue(eval.hasError)
        assertEquals(GenUiNativeContract.FORMULA_ERROR_DISPLAY_TEXT, eval.errors["ratio"])
        // Submission MUST be blocked while a displayed formula has an error.
        assertNull(
            GenUiAndroidRuntime.buildEventSubmission(
                snapshot = snap,
                draftData = snap.data,
                evalResult = eval,
                action = "submit",
                actionLabel = "确认",
                fields = listOf("denom"),
                eventId = "evt_1",
            ),
        )

        val cyclicJson = """
            {"fallback":"环","nodes":[{"id":"root","type":"Card","children":["m"]},{"id":"m","type":"Metric","label":"A","bind":"/computed/a"}],"data":{},"computed":{"a":{"ref":"/computed/b"},"b":{"ref":"/computed/a"}}}
        """.trimIndent()
        val cycleOutcome = GenUiStreamReducer.fromRenderNativeToolInput(cyclicJson, "native_cycle")
        assertFalse(cycleOutcome.valid)
        assertTrue("computed_cycle" in cycleOutcome.diagnostics.codes)
    }

    @Test
    fun streamReducerRollsBackBadBatchHandlesSeqReplayConflictAndToollessFence() {
        val reducer = GenUiStreamReducer(surfaceId = "fence_1", honorIncomingSeq = true)
        val openLine = """{"v":2,"seq":0,"op":"open","mode":"native","fallback":"方案对比"}"""
        val goodPatch = """{"seq":1,"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Card","title":"对比","children":["t"]}},{"op":"add","path":"/nodes/t","value":{"type":"Text","text":"OK"}}]}"""
        val badBatch = """{"seq":2,"op":"patch","ops":[{"op":"add","path":"/nodes/ok","value":{"type":"Text","text":"A"}},{"op":"replace","path":"/nodes/root","value":{"type":"Text","text":"swap"}}]}"""
        val sealLine = """{"seq":2,"op":"seal"}"""

        reducer.applyNormalizedLine(openLine)
        reducer.applyNormalizedLine(goodPatch)
        // Idempotent duplicate seq replay -> ignored cleanly
        reducer.applyNormalizedLine(goodPatch)
        assertTrue("ignored_duplicate_seq" in reducer.currentState().diagnostics.codes)

        // Bad batch rolls back atomically (root stays Card, "ok" node not committed)
        reducer.applyNormalizedLine(badBatch)
        assertNull(reducer.currentState().snapshot?.nodes?.get("ok"))
        assertEquals("Card", reducer.currentState().snapshot?.nodes?.get("root")?.get("type")?.jsonPrimitive?.content)

        // Seal at seq=2 succeeds cleanly
        reducer.applyNormalizedLine(sealLine)
        val finalState = reducer.finish(succeeded = true)
        assertTrue(finalState.isSealed)
        assertNotNull(finalState.snapshot)

        // Seq conflict forces rebuild
        val conflictReducer = GenUiStreamReducer(surfaceId = "fence_2", honorIncomingSeq = true)
        conflictReducer.applyNormalizedLine(openLine)
        conflictReducer.applyNormalizedLine("""{"v":2,"seq":0,"op":"open","mode":"native","fallback":"冲突"}""")
        assertTrue(conflictReducer.currentState().needsFullRebuild)

        // Tool-less top-level genui fence splits cleanly into before / surface / after
        val markdown = """
            先给你结论。

            ```genui
            {"v":2,"op":"open","mode":"native","fallback":"预算总结"}
            {"op":"patch","ops":[{"op":"add","path":"/nodes/root","value":{"type":"Card","title":"预算","children":["t"]}},{"op":"add","path":"/nodes/t","value":{"type":"Text","text":"1820 元"}}]}
            {"op":"seal"}
            ```

            确认后我再继续。
        """.trimIndent()
        val segments = GenUiNativeBridge.splitTopLevelGenUiFences(
            markdown = markdown,
            surfaceIdPrefix = "fence_12345678_p0",
            sourceMessageId = "12345678-msg",
            succeeded = true,
            allowLiveMode = false,
        )
        assertEquals(3, segments.size)
        assertEquals("先给你结论。", segments[0].text)
        assertEquals("预算总结", segments[1].text)
        assertNotNull(segments[1].surfaceJson)
        assertEquals("确认后我再继续。", segments[2].text)
    }

    @Test
    fun casualAndSimpleFactReceiveZeroCardsWhileDecisionPromptsOfferNativeUi() {
        val setting = GenerativeUiSetting(enabled = true, enableSemanticGeneration = true)
        for (casual in listOf("你好", "谢谢！", "什么是 HTTP？", "法国的首都是哪里？", "纯文本给我对比两个方案")) {
            assertFalse(
                "Expected no autonomous UI for: $casual",
                GenerativeUiPlanner.shouldOfferAutonomousNativeUi(setting, listOf(UIMessage.user(casual))),
            )
        }
        assertTrue(
            GenerativeUiPlanner.shouldOfferAutonomousNativeUi(
                setting,
                listOf(UIMessage.user("帮我比较一下成都和重庆三日游预算方案并给个滑块测算")),
            ),
        )
    }

    @Test
    fun directBindingSupportsAndroidTodoAndSearchOnlyAndNeverFabricatesCalendarOrWeather() {
        assertTrue(GenUiToolDirectBinder.isDirectBindableTool("todo_list", "android"))
        assertTrue(GenUiToolDirectBinder.isDirectBindableTool("search_web", "android"))
        assertFalse(GenUiToolDirectBinder.isDirectBindableTool("calendar_events_list", "android"))
        assertFalse(GenUiToolDirectBinder.isDirectBindableTool("weather_read", "android"))

        val todoJson = """{"ok":true,"todos":[{"id":"t1","title":"买机票","completed":true},{"id":"t2","title":"订酒店","completed":false}]}"""
        val todoSnap = GenUiToolDirectBinder.bindToolResult(
            toolName = "todo_list",
            platform = "android",
            rawJsonOutput = todoJson,
            userPrompt = "看看我的待办清单并让我勾选",
            surfaceId = "bind_todo_1",
            sourceMessageId = "m1",
            sourceToolCallId = "tc1",
        )
        assertNotNull(todoSnap)
        val preChecked = (todoSnap!!.data["checkedTodos"] as JsonArray).map { it.jsonPrimitive.content }
        assertEquals(listOf("t1"), preChecked)

        // Android SearchOrchestrator shape projection -> direct binding
        val androidSearchRaw = """{"items":[{"title":"方案 A 评测","url":"https://a.example.com/1","text":"详细评测","source_service":"Bing"},{"title":"方案 B 评测","url":"https://b.example.com/2","text":"对比分析","source_service":"Brave"}]}"""
        val projected = requireNotNull(GenUiAndroidRuntime.projectAndroidSearchWebJson(androidSearchRaw, "手机对比"))
        val searchSnap = GenUiToolDirectBinder.bindToolResult(
            toolName = "search_web",
            platform = "android",
            rawJsonOutput = projected,
            userPrompt = "帮我对比筛选这两款手机哪个好",
            surfaceId = "bind_search_1",
            sourceMessageId = "m2",
            sourceToolCallId = "tc2",
        )
        assertNotNull(searchSnap)
        // Without filtering cues, search_web must not direct-bind.
        assertNull(
            GenUiToolDirectBinder.bindToolResult(
                toolName = "search_web",
                platform = "android",
                rawJsonOutput = projected,
                userPrompt = "今天北京发生了什么新闻",
                surfaceId = "bind_search_2",
                sourceMessageId = "m3",
                sourceToolCallId = "tc3",
            ),
        )
    }

    @Test
    fun metadataDualReadsJsonStringAndJsonObjectAndEventFiltersValuesAndDerived() {
        val snap = requireNotNull(GenUiStreamReducer.fromRenderNativeToolInput(contractVectorJson, "native_dual").snapshot)
        val asStringMeta = buildJsonObject { put(GenUiNativeContract.SURFACE_METADATA_KEY, snap.toJsonString()) }
        val asObjectMeta = buildJsonObject { put(GenUiNativeContract.SURFACE_METADATA_KEY, snap.toJsonObject()) }
        assertNotNull(GenUiAndroidRuntime.readMetadataJson(asStringMeta, GenUiNativeContract.SURFACE_METADATA_KEY))
        assertNotNull(GenUiAndroidRuntime.readMetadataJson(asObjectMeta, GenUiNativeContract.SURFACE_METADATA_KEY))

        val eval = GenUiFormulaEngine.evaluate(snap.data, snap.computed)
        val submission = requireNotNull(
            GenUiAndroidRuntime.buildEventSubmission(
                snapshot = snap,
                draftData = snap.data + ("room" to JsonPrimitive(500)) + ("secretKey" to JsonPrimitive("ignored")),
                evalResult = GenUiFormulaEngine.evaluate(snap.data + ("room" to JsonPrimitive(500)), snap.computed),
                action = "submit",
                actionLabel = "确认",
                fields = listOf("room", "secretKey"),
                eventId = "evt_abc",
            ),
        )
        assertEquals(setOf("room"), submission.receipt.values.keys)
        assertEquals(500, submission.receipt.values["room"]?.jsonPrimitive?.intOrNull)
        assertEquals(1980, submission.receipt.derived["total"]?.jsonPrimitive?.intOrNull)
        assertTrue(submission.summaryText.contains("500"))
        assertTrue(submission.summaryText.contains("1980"))
    }

    @Test
    fun toolSchemasMatchFrozenContractRequiredAndAdditionalProperties() {
        val nativeSchema = GenUiNativeContract.json.parseToJsonElement(GenUiCatalog.renderNativeUiToolSchemaJson()).jsonObject
        assertEquals(false, nativeSchema["additionalProperties"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(
            listOf("fallback", "nodes", "data"),
            (nativeSchema["required"] as JsonArray).map { it.jsonPrimitive.content },
        )

        val liveSchema = GenUiNativeContract.json.parseToJsonElement(GenUiCatalog.renderLiveWidgetToolSchemaJson()).jsonObject
        assertEquals(false, liveSchema["additionalProperties"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(
            listOf("fallback", "html"),
            (liveSchema["required"] as JsonArray).map { it.jsonPrimitive.content },
        )
    }
}
