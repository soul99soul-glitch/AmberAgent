package app.amber.core.ai.generative

import kotlinx.serialization.json.*

/** Narrow, static subset of Native. Check the original input before the generic repair pass can prune it. */
internal object CronUiContract {
    private const val TEMPLATE_BYTES = 32 * 1024
    private const val MAX_NODES = 64
    private val nodeKeys = mapOf(
        "Card" to setOf("title", "subtitle", "children"),
        "Stack" to setOf("axis", "children"),
        "Grid" to setOf("columns", "children"),
        "Text" to setOf("bind", "text", "style", "format", "unit"),
        "Metric" to setOf("bind", "label", "unit", "format"),
        "Timeline" to setOf("bind", "label"),
        "BadgeRow" to setOf("bind"),
        "Callout" to setOf("title", "children", "text", "bind"),
    )
    private val unsafe = Regex(
        """(?i)(?:file|smb|ftp|content|intent)://|(?:vbscript|javascript)\s*:|data:\s*(?:image|video|audio|text|application)/""" +
            """|</?(?!https?://)[a-z][^>]*>|\x60\x60\x60\s*(?:html|script|genui|show-widget)""",
    )
    private val sectionLabel = Regex("""[\p{L} ]{1,12}""")

    private fun JsonElement.anyText(matches: (String) -> Boolean): Boolean = when (this) {
        is JsonObject -> values.any { it.anyText(matches) }
        is JsonArray -> any { it.anyText(matches) }
        is JsonPrimitive -> isString && matches(content)
    }

    private val snapshotKeys = setOf("v", "mode", "surfaceId", "revision", "sourceMessageId",
        "sourceToolCallId", "fallback", "root", "nodes", "data", "computed", "live", "initialHeight", "aspectRatio")

    private fun JsonElement?.text(): String =
        requireNotNull((this as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }) {
            "Expected non-empty text"
        }

    private fun checkSize(value: JsonElement, limit: Int) {
        require(value.toString().encodeToByteArray().size <= limit) { "Scheduled card exceeds $limit bytes" }
    }

    private fun checkListItem(type: String, item: JsonElement) {
        if (type == "BadgeRow" && item is JsonPrimitive) {
            item.text()
            return
        }
        val row = item.jsonObject
        if (type == "Timeline") {
            row["title"].text()
            for ((k, v) in row) when (k) {
                "all_day" -> require(v == JsonPrimitive(true) || v == JsonPrimitive(false))
                // Reject fields the Android timeline would silently drop (e.g. location or detail).
                "title", "start_at", "end_at", "source" -> require(v.jsonPrimitive.isString)
                else -> error("Invalid timeline field")
            }
        } else {
            row["label"].text()
            for ((k, v) in row) if (k != "label") {
                require(k in setOf("tone", "icon") && v.text() in GenUiNativeContract.VISUAL_OPTIONS.getValue(k))
            }
        }
    }

    /** Never derive a description or default from a sample value. Only bound keys can enter the card. */
    private fun fields(nodes: JsonArray, data: JsonObject?, supplied: JsonArray?, automatic: Boolean): JsonArray {
        require(nodes.size in 1..MAX_NODES) { "Expected 1..64 nodes" }
        val types = linkedMapOf<String, String>()
        for (element in nodes) {
            val node = element.jsonObject
            val type = node["type"].text()
            val allowed = requireNotNull(nodeKeys[type]) { "Unsupported scheduled component" }
            for ((key, value) in node) {
                require(key == "id" || key == "type" || key in allowed || key in GenUiNativeContract.VISUAL_OPTIONS) {
                    "Unknown scheduled node property"
                }
                when (key) {
                    "children" -> value.jsonArray.forEach { it.text() }
                    "columns" -> require(!value.jsonPrimitive.isString && value.jsonPrimitive.int in 1..3)
                    "style" -> require(value.text() in setOf("title", "muted", "body", "caption", "hero"))
                    "title", "subtitle", "label" -> {
                        val label = value.text()
                        require(label.length <= 100)
                        if (automatic) {
                            require(key != "subtitle" && sectionLabel.matches(label) &&
                                data?.anyText { it.isNotBlank() && label.contains(it.trim(), ignoreCase = true) } != true
                            ) { "Bind report headings via /data/key" }
                        }
                    }
                    "unit", "format" -> require(value.text().length <= 100)
                    else -> value.text()
                }
            }
            if ("text" in node) require("bind" !in node && !automatic) { "Bind dynamic text via /data/key" }
            val bind = node["bind"]?.text() ?: continue
            val key = bind.removePrefix("/data/")
            require(key != bind && GenUiNativeContract.isValidIdentifier(key)) { "Expected /data/key" }
            val value = data?.get(key)
            val list = type == "Timeline" || type == "BadgeRow"
            if (data != null) {
                if (list) requireNotNull(value).jsonArray.forEach { checkListItem(type, it) }
                else require(value is JsonPrimitive && value != JsonNull && value.content.isNotBlank()) { "Missing scalar field" }
            }
            val inferred = when {
                list -> "array"
                value == null -> "scalar"
                value.jsonPrimitive.isString -> "string"
                value.jsonPrimitive.booleanOrNull != null -> "boolean"
                else -> "number"
            }
            val previous = types.put(key, inferred)
            require(previous == null || previous == inferred) { "Conflicting field bindings" }
        }
        require(types.isNotEmpty() && (data == null || data.keys == types.keys)) { "Expected exactly the bound fields" }
        if (supplied != null) {
            require(supplied.size == types.size && supplied.map { it.jsonObject["key"].text() }.toSet() == types.keys)
            for (entry in supplied) {
                val field = entry.jsonObject
                require(field.keys.all { it in setOf("key", "type", "description") })
                field["description"]?.let { require(it.text().length <= 160) }
                val inferred = types.getValue(field["key"].text())
                field["type"]?.text()?.let { type ->
                    require(type == inferred || (type == "scalar" && inferred != "array") ||
                        (inferred == "scalar" && type in setOf("number", "string", "boolean")))
                }
            }
            return supplied
        }
        return JsonArray(types.map { (key, type) -> buildJsonObject { put("key", key); put("type", type) } })
    }

    fun template(layout: JsonObject, sample: JsonObject? = null): JsonObject =
        validateLayout(layout, sample, automatic = sample != null)

    private fun validateLayout(layout: JsonObject, sample: JsonObject?, automatic: Boolean): JsonObject {
        require(layout.keys.all { it == "nodes" || it == "fields" }) { "Expected only nodes and fields" }
        checkSize(layout, TEMPLATE_BYTES)
        require(!layout.anyText(unsafe::containsMatchIn)) { "Local or executable content is not supported" }
        val nodes = requireNotNull(layout["nodes"]) { "Missing nodes" }.jsonArray
        val fields = fields(nodes, sample, layout["fields"]?.jsonArray, automatic)
        // A layout-only edit has no run data. Exercise the same sealed tree checks with disposable bindings.
        val input = buildJsonObject {
            put("nodes", nodes)
            put("fallback", "preview")
            put("data", sample ?: buildJsonObject { fields.forEach { put(it.jsonObject["key"].text(), "preview") } })
        }
        val outcome = GenUiStreamReducer.fromRenderNativeToolInput(input.toString(), "preview")
        require(outcome.valid && outcome.diagnostics.codes.isEmpty()) { "Invalid scheduled layout or binding" }
        return buildJsonObject { put("nodes", nodes); put("fields", fields) }.also { checkSize(it, TEMPLATE_BYTES) }
    }

    fun arguments(raw: String, frozen: JsonObject?): String {
        require(raw.encodeToByteArray().size <= GenUiNativeContract.MAX_NATIVE_BYTES && GenUiJsonSafetyScanner.check(raw) == null)
        val input = Json.parseToJsonElement(raw).jsonObject
        val data = input.getValue("data").jsonObject
        require(!input["fallback"].text().contains("[WATCH_SILENT]", ignoreCase = true))
        require(!input.anyText(unsafe::containsMatchIn))
        if (frozen == null) {
            require(input.keys == setOf("nodes", "data", "fallback"))
            // One-off snapshots may include headings that are ineligible for automatic adoption.
            validateLayout(buildJsonObject { put("nodes", input.getValue("nodes")) }, data, automatic = false)
            return raw
        }
        require(input.keys == setOf("data", "fallback"))
        val nodes = frozen.getValue("nodes").jsonArray
        fields(nodes, data, frozen["fields"]?.jsonArray, automatic = false)
        return JsonObject(input + ("nodes" to nodes)).toString()
    }

    fun fromSurface(snapshot: GenUiSurfaceSnapshot): JsonArray =
        JsonArray(snapshot.nodes.map { (id, node) -> JsonObject(node + ("id" to JsonPrimitive(id))) })

    fun decode(raw: String): GenUiSurfaceSnapshot? = runCatching {
        require(raw.encodeToByteArray().size <= GenUiNativeContract.MAX_NATIVE_BYTES && GenUiJsonSafetyScanner.check(raw) == null)
        val json = Json.parseToJsonElement(raw).jsonObject
        require(json.keys.all { it in snapshotKeys } && json["v"] == JsonPrimitive(2) && json["mode"].text() == "native")
        require(json["revision"]?.jsonPrimitive?.int?.let { it > 0 } == true)
        json["surfaceId"].text()
        json["sourceMessageId"].text()
        require(json["root"].text() == "root" && !json["fallback"].text().contains("[WATCH_SILENT]", ignoreCase = true))
        val original = requireNotNull(GenUiSurfaceSnapshot.fromJsonString(raw))
        require(original.nodes.values.none { "id" in it })
        require(original.computed.isEmpty() && original.live == null && !json.anyText(unsafe::containsMatchIn))
        val nodes = fromSurface(original)
        fields(nodes, JsonObject(original.data), null, automatic = false)
        checkSize(buildJsonObject { put("nodes", nodes) }, TEMPLATE_BYTES)
        val outcome = GenUiValidator.validateAndAutoFix(original, isSealed = true, byteCount = raw.encodeToByteArray().size)
        require(outcome.valid && outcome.diagnostics.codes.isEmpty())
        requireNotNull(outcome.snapshot)
    }.getOrNull()
}
