package app.amber.core.ai.generative

import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

/**
 * Single source of truth for Amber GenUI 2.0 Native contract (blueprint §2.1–§2.4).
 *
 * Derives:
 * 1. Tool parameter schema (`render_native_ui`)
 * 2. Concise model prompt guidance
 * 3. Validation & autoFix rules
 * 4. Swift renderer dispatch keys
 */
object GenUiNativeContract {
    const val PROTOCOL_VERSION: Int = 2
    const val MODE_NATIVE: String = "native"
    const val MODE_LIVE: String = "live"
    const val ROOT_NODE_ID: String = "root"

    const val SURFACE_METADATA_KEY: String = "amber.genui.surface"
    const val EVENT_METADATA_KEY: String = "amber.genui.event"

    const val RENDER_NATIVE_UI_TOOL_NAME: String = "render_native_ui"
    const val RENDER_LIVE_WIDGET_TOOL_NAME: String = "render_live_widget"

    const val MAX_NODES: Int = 160
    const val MAX_DEPTH: Int = 8
    const val MAX_NATIVE_BYTES: Int = 64 * 1024
    const val MAX_LIVE_BYTES: Int = 64 * 1024
    const val DEFAULT_MAX_LIVE_CHARS: Int = 12_000
    const val MAX_LINE_BYTES: Int = 16 * 1024
    const val MAX_PATCH_OPS: Int = 32
    const val MAX_FORMULA_DEPTH: Int = 6
    const val MAX_FORMULA_OPS: Int = 32
    const val MAX_ID_LENGTH: Int = 48

    const val FORMULA_ERROR_DISPLAY_TEXT: String = "暂无法计算"

    val FORBIDDEN_KEYS: Set<String> = setOf("__proto__", "constructor", "prototype")
    val ALLOWED_FORMULA_FUNCTIONS: Set<String> = setOf(
        "add", "sub", "mul", "div", "min", "max", "round", "count", "if", "eq",
    )
    val ALLOWED_ACTIONS: Set<String> = setOf("submit", "ask", "reset")
    val ALLOWED_CHART_KINDS: Set<String> = setOf("line", "bar")
    val ALLOWED_LIVE_RUNTIMES: Set<String> = setOf("three", "motion", "lucide")

    internal val VALID_ID_REGEX = Regex("^[A-Za-z][A-Za-z0-9_-]{0,47}$")

    fun isValidIdentifier(id: String): Boolean =
        id.length in 1..MAX_ID_LENGTH && id !in FORBIDDEN_KEYS && VALID_ID_REGEX.matches(id)

    fun isRenderToolName(name: String): Boolean =
        name == RENDER_NATIVE_UI_TOOL_NAME || name == RENDER_LIVE_WIDGET_TOOL_NAME

    internal val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
}

enum class GenUiBindDirection {
    NONE,
    READ_ONLY,
    READ_WRITE,
}

enum class GenUiPrimitiveCategory {
    CONTAINER,
    DISPLAY,
    INPUT,
    ACTION,
}

/**
 * The 16 Native UI primitives defined in blueprint §2.2.
 */
enum class GenUiPrimitiveType(
    val wireName: String,
    val category: GenUiPrimitiveCategory,
    val bindDirection: GenUiBindDirection,
    val hasChildren: Boolean = false,
) {
    CARD("Card", GenUiPrimitiveCategory.CONTAINER, GenUiBindDirection.NONE, hasChildren = true),
    STACK("Stack", GenUiPrimitiveCategory.CONTAINER, GenUiBindDirection.NONE, hasChildren = true),
    GRID("Grid", GenUiPrimitiveCategory.CONTAINER, GenUiBindDirection.NONE, hasChildren = true),
    TEXT("Text", GenUiPrimitiveCategory.DISPLAY, GenUiBindDirection.READ_ONLY),
    METRIC("Metric", GenUiPrimitiveCategory.DISPLAY, GenUiBindDirection.READ_ONLY),
    CHART_BASIC("ChartBasic", GenUiPrimitiveCategory.DISPLAY, GenUiBindDirection.READ_ONLY),
    COMPARE_TABLE("CompareTable", GenUiPrimitiveCategory.DISPLAY, GenUiBindDirection.READ_ONLY),
    TIMELINE("Timeline", GenUiPrimitiveCategory.DISPLAY, GenUiBindDirection.READ_ONLY),
    PICKER("Picker", GenUiPrimitiveCategory.INPUT, GenUiBindDirection.READ_WRITE),
    CHECKLIST("Checklist", GenUiPrimitiveCategory.INPUT, GenUiBindDirection.READ_WRITE),
    TOGGLE("Toggle", GenUiPrimitiveCategory.INPUT, GenUiBindDirection.READ_WRITE),
    SLIDER("Slider", GenUiPrimitiveCategory.INPUT, GenUiBindDirection.READ_WRITE),
    INPUT("Input", GenUiPrimitiveCategory.INPUT, GenUiBindDirection.READ_WRITE),
    DATE("Date", GenUiPrimitiveCategory.INPUT, GenUiBindDirection.READ_WRITE),
    TABS("Tabs", GenUiPrimitiveCategory.CONTAINER, GenUiBindDirection.READ_WRITE, hasChildren = true),
    ACTION_BAR("ActionBar", GenUiPrimitiveCategory.ACTION, GenUiBindDirection.NONE),
    ;

    val isInput: Boolean get() = category == GenUiPrimitiveCategory.INPUT
    val isDisplay: Boolean get() = category == GenUiPrimitiveCategory.DISPLAY
    val isContainer: Boolean get() = category == GenUiPrimitiveCategory.CONTAINER

    companion object {
        private val byWireName: Map<String, GenUiPrimitiveType> = entries.associateBy { it.wireName }
        fun fromWireName(name: String?): GenUiPrimitiveType? = name?.let { byWireName[it] }
    }
}

object GenUiCatalog {
    fun supportedRenderKeys(): List<String> = GenUiPrimitiveType.entries.map { it.wireName }

    fun renderNativeUiInputSchema(): InputSchema.Obj = nativeInputSchema

    private val nativeInputSchema: InputSchema.Obj by lazy {
        val typeEnum = buildJsonArray {
            for (primitive in GenUiPrimitiveType.entries) {
                add(JsonPrimitive(primitive.wireName))
            }
        }
        val properties = buildJsonObject {
            put(
                "fallback",
                buildJsonObject {
                    put("type", "string")
                    put("minLength", 1)
                    put("description", "Concise, self-contained plain-text summary shown when the card is collapsed or unavailable.")
                },
            )
            put(
                "initialHeight",
                buildJsonObject {
                    put("type", "integer")
                    put("minimum", 80)
                    put("maximum", 1200)
                    put("description", "Optional initial placeholder height in points.")
                },
            )
            put(
                "aspectRatio",
                buildJsonObject {
                    put("type", "number")
                    put("minimum", 0.25)
                    put("maximum", 4.0)
                    put("description", "Optional width/height ratio hint.")
                },
            )
            put(
                "nodes",
                buildJsonObject {
                    put("type", "array")
                    put("minItems", 1)
                    put("maxItems", GenUiNativeContract.MAX_NODES)
                    put("description", "Flat list of UI nodes. Must contain a node with id=\"root\".")
                    put(
                        "items",
                        buildJsonObject {
                            put("type", "object")
                            put(
                                "properties",
                                buildJsonObject {
                                    put("id", buildJsonObject { put("type", "string") })
                                    put(
                                        "type",
                                        buildJsonObject {
                                            put("type", "string")
                                            put("enum", typeEnum)
                                        },
                                    )
                                    put("title", buildJsonObject { put("type", "string") })
                                    put("subtitle", buildJsonObject { put("type", "string") })
                                    put("label", buildJsonObject { put("type", "string") })
                                    put("text", buildJsonObject { put("type", "string") })
                                    put("bind", buildJsonObject {
                                        put("type", "string")
                                        put("description", "Editable controls bind to /data/<key>. Read-only displays can read /data/<key> or /computed/<key>. Example: Slider binds to /data/people; Metric displaying computed.total binds to /computed/total.")
                                    })
                                    put(
                                        "children",
                                        buildJsonObject {
                                            put("type", "array")
                                            put("items", buildJsonObject { put("type", "string") })
                                        },
                                    )
                                    put("columns", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 3) })
                                    put("axis", buildJsonObject { put("type", "string"); put("enum", buildJsonArray { add(JsonPrimitive("vertical")); add(JsonPrimitive("horizontal")) }) })
                                    put("format", buildJsonObject { put("type", "string") })
                                    put("unit", buildJsonObject { put("type", "string") })
                                    put("kind", buildJsonObject { put("type", "string"); put("enum", buildJsonArray { add(JsonPrimitive("line")); add(JsonPrimitive("bar")) }) })
                                    put("min", buildJsonObject { put("type", "number") })
                                    put("max", buildJsonObject { put("type", "number") })
                                    put("step", buildJsonObject { put("type", "number") })
                                    put("maxLength", buildJsonObject { put("type", "integer") })
                                    put("placeholder", buildJsonObject { put("type", "string") })
                                    put("action", buildJsonObject { put("type", "string"); put("enum", buildJsonArray { add(JsonPrimitive("submit")); add(JsonPrimitive("ask")); add(JsonPrimitive("reset")) }) })
                                    put(
                                        "fields",
                                        buildJsonObject {
                                            put("type", "array")
                                            put("items", buildJsonObject { put("type", "string") })
                                        },
                                    )
                                    put(
                                        "options",
                                        buildJsonObject {
                                            put("type", "array")
                                            put(
                                                "items",
                                                buildJsonObject {
                                                    put("type", "object")
                                                    put(
                                                        "properties",
                                                        buildJsonObject {
                                                            put("id", buildJsonObject { put("type", "string") })
                                                            put("label", buildJsonObject { put("type", "string") })
                                                            put("detail", buildJsonObject { put("type", "string") })
                                                        },
                                                    )
                                                    put("required", buildJsonArray { add(JsonPrimitive("id")); add(JsonPrimitive("label")) })
                                                },
                                            )
                                        },
                                    )
                                    put(
                                        "tabs",
                                        buildJsonObject {
                                            put("type", "array")
                                            put(
                                                "items",
                                                buildJsonObject {
                                                    put("type", "object")
                                                    put(
                                                        "properties",
                                                        buildJsonObject {
                                                            put("id", buildJsonObject { put("type", "string") })
                                                            put("label", buildJsonObject { put("type", "string") })
                                                            put("child", buildJsonObject { put("type", "string") })
                                                        },
                                                    )
                                                    put("required", buildJsonArray { add(JsonPrimitive("id")); add(JsonPrimitive("label")); add(JsonPrimitive("child")) })
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                            put("required", buildJsonArray { add(JsonPrimitive("id")); add(JsonPrimitive("type")) })
                        },
                    )
                },
            )
            put(
                "data",
                buildJsonObject {
                    put("type", "object")
                    put("description", "Initial validated data model keyed by ASCII identifier. Bound inputs write to /data/{key}.")
                },
            )
            put(
                "computed",
                buildJsonObject {
                    put("type", "object")
                    put("description", "Optional read-only formulas using {fn,args}, {ref:\"/data/...\"}, and finite constants. Allowed fn: add,sub,mul,div,min,max,round,count,if,eq.")
                },
            )
        }
        InputSchema.Obj(
            properties = properties,
            required = listOf("fallback", "nodes", "data"),
            description = "Render one native interactive decision/comparison/form card in the chat timeline.",
            additionalProperties = false,
        )
    }

    fun renderNativeUiToolSchemaJson(): String =
        GenUiNativeContract.json.encodeToString(InputSchema.serializer(), renderNativeUiInputSchema())

    fun renderNativeUiToolDeclaration(): Tool = Tool(
        name = GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME,
        description = "Render one native interactive decision, comparison, or parameter-tuning card inline in chat. Only use when the user benefits from choosing, comparing, or adjusting inputs; never use for casual chat, simple facts, or progress indicators.",
        parameters = { renderNativeUiInputSchema() },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { emptyList() },
    )

    fun renderLiveWidgetInputSchema(): InputSchema.Obj = liveInputSchema

    private val liveInputSchema: InputSchema.Obj by lazy {
        val runtimeEnum = buildJsonArray {
            for (rt in GenUiNativeContract.ALLOWED_LIVE_RUNTIMES) {
                add(JsonPrimitive(rt))
            }
        }
        val properties = buildJsonObject {
            put(
                "fallback",
                buildJsonObject {
                    put("type", "string")
                    put("minLength", 1)
                    put("description", "Concise, self-contained plain-text summary shown when the live widget is frozen, disabled, or unavailable.")
                },
            )
            put(
                "initialHeight",
                buildJsonObject {
                    put("type", "integer")
                    put("minimum", 96)
                    put("maximum", 720)
                    put("description", "Optional initial inline height in points (clamped to platform cap).")
                },
            )
            put(
                "aspectRatio",
                buildJsonObject {
                    put("type", "number")
                    put("minimum", 0.25)
                    put("maximum", 4.0)
                    put("description", "Optional width/height ratio hint.")
                },
            )
            put(
                "html",
                buildJsonObject {
                    put("type", "string")
                    put("minLength", 1)
                    put("description", "Self-contained offline HTML/CSS/JS document using CSS theme vars (--bg,--fg,--surface,--primary) and optional local runtimes. No remote URLs, fetch, iframes, or inline event attributes.")
                },
            )
            put(
                "runtime",
                buildJsonObject {
                    put("type", "array")
                    put("description", "Optional local bundled runtimes required by the widget (e.g. [\"three\"]).")
                    put(
                        "items",
                        buildJsonObject {
                            put("type", "string")
                            put("enum", runtimeEnum)
                        },
                    )
                },
            )
        }
        InputSchema.Obj(
            properties = properties,
            required = listOf("fallback", "html"),
            description = "Render one strictly offline interactive inline live widget (continuous simulation, canvas drag, or 3D) when native controls cannot express it.",
            additionalProperties = false,
        )
    }

    fun renderLiveWidgetToolSchemaJson(): String =
        GenUiNativeContract.json.encodeToString(InputSchema.serializer(), renderLiveWidgetInputSchema())

    fun renderLiveWidgetToolDeclaration(): Tool = Tool(
        name = GenUiNativeContract.RENDER_LIVE_WIDGET_TOOL_NAME,
        description = "Render one strictly offline inline interactive live widget (continuous curve, free dragging, physics simulator, or 3D) ONLY when native controls cannot express it. Never use for tables, basic charts, forms, or progress indicators.",
        parameters = { renderLiveWidgetInputSchema() },
        needsApproval = false,
        allowsAutoApproval = true,
        execute = { emptyList() },
    )

    /**
     * Shortest model-facing guidance derived from the single 16-primitive catalog (§4.1).
     * Never dual-injects legacy v1 `task-ui` syntax.
     */
    fun buildPromptGuidance(
        hasNativeTool: Boolean,
        allowFenceFallback: Boolean,
        hasLiveTool: Boolean = false,
        allowLiveFence: Boolean = false,
    ): String {
        if (!hasNativeTool && !allowFenceFallback && !hasLiveTool && !allowLiveFence) return ""
        val primitiveList = supportedRenderKeys().joinToString(", ")
        return buildString {
            appendLine("**Amber Native UI v2**")
            appendLine("先用一两句给出结论。闲聊和简单问题只用文字。已有工具结果能直接显示时，别再重抄一张卡。")
            if (hasNativeTool) {
                appendLine("用户需要选择、比较、填参、多方案取舍或多段行程时，调用 `${GenUiNativeContract.RENDER_NATIVE_UI_TOOL_NAME}`。普通表和简单图优先原生。")
            } else if (allowFenceFallback) {
                appendLine("用户需要选择、比较、填参、多方案取舍时，可用独占行 `genui` JSONL 围栏（首行 `{\"v\":2,\"op\":\"open\",\"mode\":\"native\",\"fallback\":\"...\"}`，后续 `patch` 仅操作 `/nodes/{id}`、`/data/{key}`、`/computed/{key}`，末行 `{\"op\":\"seal\"}`）。")
            }
            if (hasLiveTool) {
                appendLine("表单、预算滑块和分栏选择，即使要求更精美，也优先用原生卡片。只有交互本身需要原生控件无法表达的连续推演、自由拖动、物理模拟器或 3D，才用 `${GenUiNativeContract.RENDER_LIVE_WIDGET_TOOL_NAME}`（纯离线 HTML，严禁外网/CDN/inline 事件属性，可选本地 runtime: [\"three\"]）。")
            } else if (allowLiveFence) {
                appendLine("只有连续推演、自由拖动、模拟器或 3D 且原生控件无法表达时，可用 `genui` 围栏 `mode:\"live\"`（仅整项 `add /live/html` 与可选 `add /live/runtime`，末行 `seal`）。")
            }
            appendLine("每轮最多选一个主交互面，绝不把等待进度做成卡。")
            if (hasNativeTool || allowFenceFallback) {
                appendLine("可用原语（共 16 个）：$primitiveList。根节点固定 id=\"root\"，提供非空 fallback，ActionBar 仅允许 submit/ask/reset 并显式声明 fields。")
                appendLine("可编辑控件写入 /data/<key>，只读公式结果从 /computed/<key> 读取。例如 Slider 绑定 /data/people，显示 computed.total 的 Metric 绑定 /computed/total。")
                appendLine("本地公式仅支持结构化树 {fn,args} / {ref:\"/data/...\"} / 常量，函数限 add/sub/mul/div/min/max/round/count/if/eq。")
            }
            if (hasNativeTool || hasLiveTool) {
                appendLine("工具返回失败时，按错误提示修正参数再调用。只有本次调用生成卡片后，才告诉用户卡片已生成。若本轮已有卡片，不要再生成第二张。")
            }
        }.trim()
    }
}

@Serializable
data class GenUiSurfaceSnapshot(
    val v: Int = GenUiNativeContract.PROTOCOL_VERSION,
    val surfaceId: String,
    val mode: String = GenUiNativeContract.MODE_NATIVE,
    val revision: Int = 1,
    val sourceMessageId: String = "",
    val sourceToolCallId: String? = null,
    val fallback: String,
    val initialHeight: Int? = null,
    val aspectRatio: Double? = null,
    val root: String = GenUiNativeContract.ROOT_NODE_ID,
    val nodes: Map<String, JsonObject> = emptyMap(),
    val data: Map<String, JsonElement> = emptyMap(),
    val computed: Map<String, JsonElement> = emptyMap(),
    val live: JsonObject? = null,
) {
    fun toJsonString(): String = GenUiNativeContract.json.encodeToString(this)

    fun toJsonObject(): JsonObject =
        GenUiNativeContract.json.parseToJsonElement(toJsonString()).jsonObject

    companion object {
        fun fromJsonString(raw: String): GenUiSurfaceSnapshot? = runCatching {
            GenUiNativeContract.json.decodeFromString<GenUiSurfaceSnapshot>(raw)
        }.getOrNull()
    }
}

@Serializable
data class GenUiEventReceipt(
    val v: Int = GenUiNativeContract.PROTOCOL_VERSION,
    val eventId: String,
    val surfaceId: String,
    val revision: Int,
    val sourceMessageId: String,
    val action: String,
    val values: Map<String, JsonElement> = emptyMap(),
    val derived: Map<String, JsonElement> = emptyMap(),
) {
    fun toJsonString(): String = GenUiNativeContract.json.encodeToString(this)

    companion object {
        fun fromJsonString(raw: String): GenUiEventReceipt? = runCatching {
            GenUiNativeContract.json.decodeFromString<GenUiEventReceipt>(raw)
        }.getOrNull()
    }
}

@Serializable
data class GenUiValidationDiagnostics(
    val codes: List<String> = emptyList(),
    val byteCount: Int = 0,
    val fixCount: Int = 0,
    val elapsedMs: Long = 0,
    val detail: String? = null,
)

@Serializable
data class GenUiEvaluationResult(
    val values: Map<String, JsonElement> = emptyMap(),
    val errors: Map<String, String> = emptyMap(),
    val affectedComputedKeys: List<String> = emptyList(),
) {
    val hasError: Boolean get() = errors.isNotEmpty()
    fun toJsonString(): String = GenUiNativeContract.json.encodeToString(this)
}

/**
 * Deterministic, side-effect-free structured formula evaluator (blueprint §2.2).
 *
 * Accepts only `{fn, args}`, `{ref}`, and finite primitives.
 * Enforces depth <= 6, ops <= 32, acyclic dependency graph, and incremental
 * dependency-driven re-evaluation when specific `/data/{key}` keys change.
 */
object GenUiFormulaEngine {
    private data class FormulaAnalysis(
        val dependencies: Set<String>,
        val opCount: Int,
        val maxDepth: Int,
        val error: String? = null,
    )

    fun validateFormula(expr: JsonElement): String? {
        val analysis = analyze(expr, depth = 1)
        return analysis.error
    }

    /**
     * Evaluate all computed formulas or only the ones transitively affected by [changedDataKeys].
     * When [changedDataKeys] is null, evaluates the full dependency graph in topological order.
     */
    fun evaluate(
        data: Map<String, JsonElement>,
        computed: Map<String, JsonElement>,
        previousValues: Map<String, JsonElement> = emptyMap(),
        previousErrors: Map<String, String> = emptyMap(),
        changedDataKeys: Set<String>? = null,
    ): GenUiEvaluationResult {
        if (computed.isEmpty()) {
            return GenUiEvaluationResult()
        }

        val analyses = LinkedHashMap<String, FormulaAnalysis>(computed.size)
        val computedDeps = LinkedHashMap<String, Set<String>>(computed.size)
        val reverseDataDeps = mutableMapOf<String, MutableSet<String>>()
        val reverseComputedDeps = mutableMapOf<String, MutableSet<String>>()

        for ((key, expr) in computed) {
            val analysis = analyze(expr, depth = 1)
            analyses[key] = analysis
            val cDeps = mutableSetOf<String>()
            for (ref in analysis.dependencies) {
                if (ref.startsWith("/data/")) {
                    val dataKey = ref.removePrefix("/data/")
                    reverseDataDeps.getOrPut(dataKey) { mutableSetOf() }.add(key)
                } else if (ref.startsWith("/computed/")) {
                    val depKey = ref.removePrefix("/computed/")
                    cDeps.add(depKey)
                    reverseComputedDeps.getOrPut(depKey) { mutableSetOf() }.add(key)
                }
            }
            computedDeps[key] = cDeps
        }

        val (topoOrder, cyclicKeys) = topologicalOrder(computed.keys, computedDeps)

        val keysToEvaluate: Set<String> = if (changedDataKeys == null) {
            computed.keys
        } else {
            val dirty = LinkedHashSet<String>()
            val queue = ArrayDeque<String>()
            for (dataKey in changedDataKeys) {
                reverseDataDeps[dataKey]?.forEach { target ->
                    if (dirty.add(target)) queue.addLast(target)
                }
            }
            // Re-include any cyclic keys so errors remain consistent.
            for (cyclic in cyclicKeys) {
                if (dirty.add(cyclic)) queue.addLast(cyclic)
            }
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                reverseComputedDeps[current]?.forEach { dependent ->
                    if (dirty.add(dependent)) queue.addLast(dependent)
                }
            }
            dirty
        }

        val outValues = LinkedHashMap<String, JsonElement>(previousValues)
        val outErrors = LinkedHashMap<String, String>(previousErrors)

        // Remove stale entries for keys no longer present in computed
        outValues.keys.retainAll(computed.keys)
        outErrors.keys.retainAll(computed.keys)

        val evaluatedOrder = mutableListOf<String>()

        for (key in topoOrder) {
            if (key !in keysToEvaluate) continue
            evaluatedOrder.add(key)
            val analysis = analyses[key]
            if (analysis?.error != null) {
                outValues.remove(key)
                outErrors[key] = GenUiNativeContract.FORMULA_ERROR_DISPLAY_TEXT
                continue
            }
            val expr = computed[key]!!
            val evalValue = evalNode(expr, data, outValues, outErrors)
            if (evalValue == null) {
                outValues.remove(key)
                outErrors[key] = GenUiNativeContract.FORMULA_ERROR_DISPLAY_TEXT
            } else {
                outErrors.remove(key)
                outValues[key] = evalValue
            }
        }

        for (cyclic in cyclicKeys) {
            if (cyclic in keysToEvaluate || cyclic !in outErrors) {
                outValues.remove(cyclic)
                outErrors[cyclic] = GenUiNativeContract.FORMULA_ERROR_DISPLAY_TEXT
                if (cyclic !in evaluatedOrder) evaluatedOrder.add(cyclic)
            }
        }

        return GenUiEvaluationResult(
            values = outValues,
            errors = outErrors,
            affectedComputedKeys = evaluatedOrder,
        )
    }

    fun hasCycle(computed: Map<String, JsonElement>): Boolean {
        val deps = LinkedHashMap<String, Set<String>>(computed.size)
        for ((key, expr) in computed) {
            val analysis = analyze(expr, depth = 1)
            deps[key] = analysis.dependencies
                .filter { it.startsWith("/computed/") }
                .map { it.removePrefix("/computed/") }
                .toSet()
        }
        return topologicalOrder(computed.keys, deps).second.isNotEmpty()
    }

    private fun topologicalOrder(
        keys: Set<String>,
        computedDeps: Map<String, Set<String>>,
    ): Pair<List<String>, Set<String>> {
        val inDegree = LinkedHashMap<String, Int>(keys.size)
        val dependents = LinkedHashMap<String, MutableList<String>>(keys.size)
        for (k in keys) {
            inDegree[k] = 0
            dependents[k] = mutableListOf()
        }
        for (k in keys) {
            for (dep in computedDeps[k].orEmpty()) {
                if (dep in keys) {
                    inDegree[k] = (inDegree[k] ?: 0) + 1
                    dependents[dep]?.add(k)
                }
            }
        }
        val queue = ArrayDeque<String>()
        for ((k, deg) in inDegree) {
            if (deg == 0) queue.addLast(k)
        }
        val order = ArrayList<String>(keys.size)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            order.add(current)
            for (next in dependents[current].orEmpty()) {
                val updated = (inDegree[next] ?: 0) - 1
                inDegree[next] = updated
                if (updated == 0) queue.addLast(next)
            }
        }
        val cyclic = keys.filterTo(LinkedHashSet()) { it !in order }
        return order to cyclic
    }

    private fun analyze(expr: JsonElement, depth: Int): FormulaAnalysis {
        if (depth > GenUiNativeContract.MAX_FORMULA_DEPTH) {
            return FormulaAnalysis(emptySet(), 0, depth, "formula_depth_exceeded")
        }
        return when (expr) {
            is JsonPrimitive -> {
                if (expr is JsonNull) {
                    FormulaAnalysis(emptySet(), 1, depth, "formula_null_literal")
                } else if (!expr.isString && expr.booleanOrNull == null) {
                    val d = expr.doubleOrNull
                    if (d == null || !d.isFinite()) {
                        FormulaAnalysis(emptySet(), 1, depth, "formula_non_finite_constant")
                    } else {
                        FormulaAnalysis(emptySet(), 1, depth, null)
                    }
                } else {
                    FormulaAnalysis(emptySet(), 1, depth, null)
                }
            }
            is JsonObject -> {
                val ref = expr["ref"]?.let { (it as? JsonPrimitive)?.contentOrNull }
                val fn = expr["fn"]?.let { (it as? JsonPrimitive)?.contentOrNull }
                when {
                    ref != null && expr.size == 1 -> {
                        if (!isValidRefPath(ref)) {
                            FormulaAnalysis(emptySet(), 1, depth, "formula_invalid_ref")
                        } else {
                            FormulaAnalysis(setOf(ref), 1, depth, null)
                        }
                    }
                    fn != null -> {
                        if (fn !in GenUiNativeContract.ALLOWED_FORMULA_FUNCTIONS) {
                            return FormulaAnalysis(emptySet(), 1, depth, "formula_unknown_fn")
                        }
                        if (expr.keys.any { it != "fn" && it != "args" }) {
                            return FormulaAnalysis(emptySet(), 1, depth, "formula_invalid_keys")
                        }
                        val args = expr["args"] as? JsonArray
                            ?: return FormulaAnalysis(emptySet(), 1, depth, "formula_missing_args")
                        if (!isValidArity(fn, args.size)) {
                            return FormulaAnalysis(emptySet(), 1, depth, "formula_invalid_arity")
                        }
                        val deps = mutableSetOf<String>()
                        var totalOps = 1
                        var maxD = depth
                        for (arg in args) {
                            val sub = analyze(arg, depth + 1)
                            if (sub.error != null) return sub
                            deps.addAll(sub.dependencies)
                            totalOps += sub.opCount
                            maxD = max(maxD, sub.maxDepth)
                            if (totalOps > GenUiNativeContract.MAX_FORMULA_OPS) {
                                return FormulaAnalysis(deps, totalOps, maxD, "formula_ops_exceeded")
                            }
                        }
                        FormulaAnalysis(deps, totalOps, maxD, null)
                    }
                    else -> FormulaAnalysis(emptySet(), 1, depth, "formula_invalid_node")
                }
            }
            is JsonArray -> FormulaAnalysis(emptySet(), 1, depth, "formula_array_not_allowed")
        }
    }

    private fun isValidRefPath(path: String): Boolean {
        val parts = path.split("/")
        if (parts.size != 3 || parts[0].isNotEmpty()) return false
        val root = parts[1]
        val key = parts[2]
        return (root == "data" || root == "computed") && GenUiNativeContract.isValidIdentifier(key)
    }

    private fun isValidArity(fn: String, count: Int): Boolean = when (fn) {
        "add", "mul", "min", "max" -> count >= 1
        "sub", "div", "eq" -> count == 2
        "round" -> count in 1..2
        "count" -> count == 1
        "if" -> count == 3
        else -> false
    }

    private fun evalNode(
        expr: JsonElement,
        data: Map<String, JsonElement>,
        computedValues: Map<String, JsonElement>,
        computedErrors: Map<String, String>,
    ): JsonElement? {
        return when (expr) {
            is JsonPrimitive -> {
                if (expr is JsonNull) return null
                if (!expr.isString && expr.booleanOrNull == null) {
                    val d = expr.doubleOrNull ?: return null
                    normalizeNumber(d)
                } else {
                    expr
                }
            }
            is JsonObject -> {
                val ref = (expr["ref"] as? JsonPrimitive)?.contentOrNull
                if (ref != null) {
                    return resolveRef(ref, data, computedValues, computedErrors)
                }
                val fn = (expr["fn"] as? JsonPrimitive)?.contentOrNull ?: return null
                val args = expr["args"] as? JsonArray ?: return null
                when (fn) {
                    "add" -> {
                        var sum = 0.0
                        for (arg in args) {
                            val v = evalNumber(arg, data, computedValues, computedErrors) ?: return null
                            sum += v
                            if (abs(sum) > MAX_SAFE_INTEGER) return null
                        }
                        normalizeNumber(sum)
                    }
                    "sub" -> {
                        val a = evalNumber(args[0], data, computedValues, computedErrors) ?: return null
                        val b = evalNumber(args[1], data, computedValues, computedErrors) ?: return null
                        normalizeNumber(a - b)
                    }
                    "mul" -> {
                        var prod = 1.0
                        for (arg in args) {
                            val v = evalNumber(arg, data, computedValues, computedErrors) ?: return null
                            prod *= v
                            if (abs(prod) > MAX_SAFE_INTEGER) return null
                        }
                        normalizeNumber(prod)
                    }
                    "div" -> {
                        val a = evalNumber(args[0], data, computedValues, computedErrors) ?: return null
                        val b = evalNumber(args[1], data, computedValues, computedErrors) ?: return null
                        if (b == 0.0) return null
                        normalizeNumber(a / b)
                    }
                    "min" -> {
                        var best: Double? = null
                        for (arg in args) {
                            val v = evalNumber(arg, data, computedValues, computedErrors) ?: return null
                            best = if (best == null) v else min(best, v)
                        }
                        best?.let(::normalizeNumber)
                    }
                    "max" -> {
                        var best: Double? = null
                        for (arg in args) {
                            val v = evalNumber(arg, data, computedValues, computedErrors) ?: return null
                            best = if (best == null) v else max(best, v)
                        }
                        best?.let(::normalizeNumber)
                    }
                    "round" -> {
                        val v = evalNumber(args[0], data, computedValues, computedErrors) ?: return null
                        val digits = if (args.size == 2) {
                            val d = evalNumber(args[1], data, computedValues, computedErrors) ?: return null
                            d.toInt().coerceIn(0, 6)
                        } else {
                            0
                        }
                        val factor = 10.0.pow(digits)
                        val scaled = v * factor
                        if (!scaled.isFinite()) return null
                        normalizeNumber(round(scaled) / factor)
                    }
                    "count" -> {
                        val target = evalNode(args[0], data, computedValues, computedErrors) ?: return null
                        when (target) {
                            is JsonArray -> JsonPrimitive(target.size)
                            is JsonObject -> JsonPrimitive(target.size)
                            is JsonPrimitive -> if (target.isString) JsonPrimitive(target.content.length) else null
                        }
                    }
                    "eq" -> {
                        val a = evalNode(args[0], data, computedValues, computedErrors) ?: return null
                        val b = evalNode(args[1], data, computedValues, computedErrors) ?: return null
                        JsonPrimitive(elementsEqual(a, b))
                    }
                    "if" -> {
                        val cond = evalNode(args[0], data, computedValues, computedErrors) ?: return null
                        val truthy = (cond as? JsonPrimitive)?.booleanOrNull ?: return null
                        evalNode(if (truthy) args[1] else args[2], data, computedValues, computedErrors)
                    }
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun resolveRef(
        path: String,
        data: Map<String, JsonElement>,
        computedValues: Map<String, JsonElement>,
        computedErrors: Map<String, String>,
    ): JsonElement? {
        return when {
            path.startsWith("/data/") -> {
                val key = path.removePrefix("/data/")
                val raw = data[key] ?: return null
                when {
                    raw is JsonNull -> null
                    raw is JsonPrimitive && !raw.isString && raw.booleanOrNull == null ->
                        raw.doubleOrNull?.let(::normalizeNumber)
                    else -> raw
                }
            }
            path.startsWith("/computed/") -> {
                val key = path.removePrefix("/computed/")
                if (key in computedErrors) return null
                computedValues[key]
            }
            else -> null
        }
    }

    private fun evalNumber(
        expr: JsonElement,
        data: Map<String, JsonElement>,
        computedValues: Map<String, JsonElement>,
        computedErrors: Map<String, String>,
    ): Double? {
        val value = evalNode(expr, data, computedValues, computedErrors) as? JsonPrimitive ?: return null
        if (value.isString || value.booleanOrNull != null) return null
        return value.doubleOrNull
    }

    private fun elementsEqual(a: JsonElement, b: JsonElement): Boolean {
        if (a is JsonPrimitive && b is JsonPrimitive) {
            val numA = if (!a.isString && a.booleanOrNull == null) a.doubleOrNull else null
            val numB = if (!b.isString && b.booleanOrNull == null) b.doubleOrNull else null
            if (numA != null && numB != null) {
                return abs(numA - numB) < 1e-9
            }
        }
        return a == b
    }

    // Double can represent every whole unit only through 2^53 - 1. Never publish a
    // rounded or saturated integer outside this range as a successful computation.
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991.0

    private fun normalizeNumber(value: Double): JsonPrimitive? {
        if (!value.isFinite() || abs(value) > MAX_SAFE_INTEGER) return null
        val integral = value.toLong()
        return if (integral.toDouble() == value) JsonPrimitive(integral) else JsonPrimitive(value)
    }
}
