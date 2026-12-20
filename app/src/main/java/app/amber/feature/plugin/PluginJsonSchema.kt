package app.amber.feature.plugin

import app.amber.ai.core.InputSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class PluginJsonSchemaIssue(
    val path: String,
    val message: String,
) {
    override fun toString(): String = "$path：$message"
}

class PluginJsonSchemaException(
    val issue: PluginJsonSchemaIssue,
) : IllegalArgumentException("JSON Schema $issue")

/**
 * Bounded JSON Schema validator & value enforcer shared by plugin `input_schema`
 * and `output_schema` (§2 cross-platform contract).
 *
 * Supported keywords:
 * - Structural: `type`, `properties`, `required`, `items`, `additionalProperties`, `enum`, `description`
 * - Constraints & metadata: `minItems`, `maxItems`, `minLength`, `maxLength`, `minimum`, `maximum`, `default`
 *
 * Unknown keywords are rejected with a clear JSON path and message.
 */
data class PluginJsonSchema(
    val raw: JsonObject,
) {
    init {
        val issues = schemaIssues(raw, "$")
        if (issues.isNotEmpty()) {
            throw PluginJsonSchemaException(issues.first())
        }
    }

    val inputSchemaIssues: List<PluginJsonSchemaIssue>
        get() {
            val issues = mutableListOf<PluginJsonSchemaIssue>()
            val types = extractTypes(raw)
            val properties = raw["properties"] as? JsonObject
            val isObject = types?.contains("object") == true || (types == null && properties != null)
            if (!isObject) {
                issues += PluginJsonSchemaIssue("$", "input_schema 根节点必须是 object。")
            }
            if (properties == null) {
                issues += PluginJsonSchemaIssue("$.properties", "input_schema 根节点必须明确声明 properties。")
            }
            if (types != null && types.any { it != "object" }) {
                issues += PluginJsonSchemaIssue("$.type", "input_schema 根节点只能允许 object。")
            }
            if (properties != null) {
                for (name in properties.keys.sorted()) {
                    if (!PluginNames.isValidMemberName(name)) {
                        issues += PluginJsonSchemaIssue("$.properties.$name", "输入名无效。")
                    }
                }
                val required = extractStringList(raw["required"])
                if (required != null) {
                    for (name in required) {
                        if (name !in properties) {
                            issues += PluginJsonSchemaIssue("$.required", "required 字段「$name」未在 properties 中声明。")
                        }
                    }
                }
            }
            return issues
        }

    fun validateValue(candidate: JsonElement): List<PluginJsonSchemaIssue> =
        validateValue(candidate, raw, "$")

    fun allowsLegacyOutputType(output: String): Boolean {
        if (output == "json") return true
        val types = extractTypes(raw) ?: return true
        if (output == "number" && "integer" in types) return true
        return output in types
    }

    /**
     * Converts a validated object `input_schema` into [InputSchema.Obj], preserving all
     * property constraints (`minItems`, `maxItems`, `minLength`, `maxLength`, `minimum`,
     * `maximum`, `default`, `enum`, `items`, etc.) verbatim for provider forwarding.
     */
    fun toInputSchemaObj(): InputSchema.Obj = InputSchema.Obj(
        properties = (raw["properties"] as? JsonObject) ?: JsonObject(emptyMap()),
        required = extractStringList(raw["required"])?.ifEmpty { null },
        description = (raw["description"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
        additionalProperties = (raw["additionalProperties"] as? JsonPrimitive)?.booleanOrNull,
    )

    fun canonicalJsonString(): String = canonicalJsonString(raw)

    companion object {
        private val SUPPORTED_TYPES = setOf(
            "string", "number", "integer", "boolean", "object", "array", "null",
        )

        val ALLOWED_KEYWORDS: Set<String> = setOf(
            "type",
            "properties",
            "required",
            "items",
            "additionalProperties",
            "enum",
            "description",
            "minItems",
            "maxItems",
            "minLength",
            "maxLength",
            "minimum",
            "maximum",
            "default",
        )

        fun parse(rawJson: String, json: Json = PluginJsonCodec): PluginJsonSchema {
            val element = runCatching { json.parseToJsonElement(rawJson) }.getOrElse {
                throw PluginJsonSchemaException(PluginJsonSchemaIssue("$", "JSON Schema 不是合法 JSON：${it.message}"))
            }
            val obj = element as? JsonObject
                ?: throw PluginJsonSchemaException(PluginJsonSchemaIssue("$", "Schema 节点必须是 JSON object。"))
            return PluginJsonSchema(obj)
        }

        fun legacyInputSchema(inputs: Map<String, String>): PluginJsonSchema {
            val props = buildJsonObject {
                inputs.keys.sorted().forEach { key ->
                    val wireType = when (inputs.getValue(key)) {
                        "number" -> "number"
                        "integer" -> "integer"
                        "boolean" -> "boolean"
                        "array" -> "array"
                        "object" -> "object"
                        else -> "string"
                    }
                    put(key, buildJsonObject { put("type", wireType) })
                }
            }
            val req = buildJsonArray {
                inputs.keys.sorted().forEach { add(JsonPrimitive(it)) }
            }
            return PluginJsonSchema(
                buildJsonObject {
                    put("type", "object")
                    put("properties", props)
                    put("required", req)
                    put("additionalProperties", false)
                }
            )
        }

        fun legacyOutputSchema(output: String): PluginJsonSchema = when (output) {
            "object", "array", "string", "number", "integer", "boolean" ->
                PluginJsonSchema(buildJsonObject { put("type", output) })
            else -> PluginJsonSchema(JsonObject(emptyMap()))
        }

        fun schemaIssues(element: JsonElement, path: String = "$"): List<PluginJsonSchemaIssue> {
            val obj = element as? JsonObject
                ?: return listOf(PluginJsonSchemaIssue(path, "Schema 节点必须是 JSON object。"))
            val issues = mutableListOf<PluginJsonSchemaIssue>()

            for (key in obj.keys.sorted()) {
                if (key !in ALLOWED_KEYWORDS) {
                    issues += PluginJsonSchemaIssue("$path.$key", "不支持的 JSON Schema 关键字。")
                }
            }

            obj["type"]?.let { rawType ->
                when (rawType) {
                    is JsonPrimitive -> {
                        if (!rawType.isString) {
                            issues += PluginJsonSchemaIssue("$path.type", "type 必须是字符串或字符串数组。")
                        } else if (rawType.content !in SUPPORTED_TYPES) {
                            issues += PluginJsonSchemaIssue("$path.type", "不支持的 type「${rawType.content}」。")
                        }
                    }
                    is JsonArray -> {
                        val parsed = mutableListOf<String>()
                        rawType.forEachIndexed { idx, item ->
                            val prim = item as? JsonPrimitive
                            if (prim == null || !prim.isString) {
                                issues += PluginJsonSchemaIssue("$path.type[$idx]", "type 数组只能包含字符串。")
                            } else {
                                parsed += prim.content
                                if (prim.content !in SUPPORTED_TYPES) {
                                    issues += PluginJsonSchemaIssue("$path.type[$idx]", "不支持的 type「${prim.content}」。")
                                }
                            }
                        }
                        if (rawType.isEmpty() || parsed.toSet().size != parsed.size) {
                            issues += PluginJsonSchemaIssue("$path.type", "type 数组不能为空且不能重复。")
                        }
                    }
                    else -> {
                        issues += PluginJsonSchemaIssue("$path.type", "type 必须是字符串或字符串数组。")
                    }
                }
            }

            obj["properties"]?.let { rawProps ->
                val props = rawProps as? JsonObject
                if (props == null) {
                    issues += PluginJsonSchemaIssue("$path.properties", "properties 必须是 JSON object。")
                } else {
                    for (name in props.keys.sorted()) {
                        issues += schemaIssues(props.getValue(name), "$path.properties.$name")
                    }
                }
            }

            obj["required"]?.let { rawReq ->
                val arr = rawReq as? JsonArray
                if (arr == null) {
                    issues += PluginJsonSchemaIssue("$path.required", "required 必须是字符串数组。")
                } else {
                    val names = mutableListOf<String>()
                    arr.forEachIndexed { idx, item ->
                        val prim = item as? JsonPrimitive
                        if (prim == null || !prim.isString) {
                            issues += PluginJsonSchemaIssue("$path.required[$idx]", "required 只能包含字符串。")
                        } else {
                            names += prim.content
                        }
                    }
                    if (names.toSet().size != names.size) {
                        issues += PluginJsonSchemaIssue("$path.required", "required 不能包含重复字段。")
                    }
                }
            }

            obj["items"]?.let { rawItems ->
                if (rawItems is JsonObject) {
                    issues += schemaIssues(rawItems, "$path.items")
                } else {
                    issues += PluginJsonSchemaIssue("$path.items", "items 必须是 Schema object。")
                }
            }

            obj["additionalProperties"]?.let { rawAdditional ->
                val prim = rawAdditional as? JsonPrimitive
                if (prim == null || prim.isString || prim.booleanOrNull == null) {
                    issues += PluginJsonSchemaIssue("$path.additionalProperties", "additionalProperties 必须是 boolean。")
                }
            }

            obj["enum"]?.let { rawEnum ->
                val arr = rawEnum as? JsonArray
                if (arr == null || arr.isEmpty()) {
                    issues += PluginJsonSchemaIssue("$path.enum", "enum 必须是非空数组。")
                }
            }

            obj["description"]?.let { rawDesc ->
                val prim = rawDesc as? JsonPrimitive
                if (prim == null || !prim.isString) {
                    issues += PluginJsonSchemaIssue("$path.description", "description 必须是字符串。")
                }
            }

            // Non-negative integer constraints: minItems / maxItems / minLength / maxLength
            val minItems = validateNonNegativeInt(obj["minItems"], "$path.minItems", issues)
            val maxItems = validateNonNegativeInt(obj["maxItems"], "$path.maxItems", issues)
            if (minItems != null && maxItems != null && maxItems < minItems) {
                issues += PluginJsonSchemaIssue("$path.maxItems", "maxItems 必须大于或等于 minItems。")
            }

            val minLength = validateNonNegativeInt(obj["minLength"], "$path.minLength", issues)
            val maxLength = validateNonNegativeInt(obj["maxLength"], "$path.maxLength", issues)
            if (minLength != null && maxLength != null && maxLength < minLength) {
                issues += PluginJsonSchemaIssue("$path.maxLength", "maxLength 必须大于或等于 minLength。")
            }

            // Finite numeric constraints: minimum / maximum
            val minimum = validateFiniteNumber(obj["minimum"], "$path.minimum", issues)
            val maximum = validateFiniteNumber(obj["maximum"], "$path.maximum", issues)
            if (minimum != null && maximum != null && maximum < minimum) {
                issues += PluginJsonSchemaIssue("$path.maximum", "maximum 必须大于或等于 minimum。")
            }

            // `default`: any JSON value is passively accepted without breaking decoding.

            val types = extractTypes(obj)
            if (types != null && "object" !in types && obj.containsKey("properties")) {
                issues += PluginJsonSchemaIssue("$path.properties", "带 properties 的节点必须允许 object。")
            }
            return issues
        }

        private fun validateNonNegativeInt(
            element: JsonElement?,
            path: String,
            issues: MutableList<PluginJsonSchemaIssue>,
        ): Long? {
            if (element == null) return null
            val prim = element as? JsonPrimitive
            if (prim == null || prim.isString || prim.booleanOrNull != null) {
                issues += PluginJsonSchemaIssue(path, "必须是非负整数。")
                return null
            }
            val longVal = prim.longOrNull
            if (longVal != null && longVal >= 0L) return longVal
            val doubleVal = prim.doubleOrNull
            if (doubleVal != null && doubleVal.isFinite() && doubleVal >= 0.0 && doubleVal % 1.0 == 0.0) {
                return doubleVal.toLong()
            }
            issues += PluginJsonSchemaIssue(path, "必须是非负整数。")
            return null
        }

        private fun validateFiniteNumber(
            element: JsonElement?,
            path: String,
            issues: MutableList<PluginJsonSchemaIssue>,
        ): Double? {
            if (element == null) return null
            val prim = element as? JsonPrimitive
            if (prim == null || prim.isString || prim.booleanOrNull != null) {
                issues += PluginJsonSchemaIssue(path, "必须是数字。")
                return null
            }
            val value = prim.doubleOrNull
            if (value == null || !value.isFinite()) {
                issues += PluginJsonSchemaIssue(path, "必须是有限数字。")
                return null
            }
            return value
        }

        private fun validateValue(
            candidate: JsonElement,
            schema: JsonObject,
            path: String,
        ): List<PluginJsonSchemaIssue> {
            val issues = mutableListOf<PluginJsonSchemaIssue>()

            (schema["enum"] as? JsonArray)?.let { enumValues ->
                if (enumValues.none { jsonValuesEqual(it, candidate) }) {
                    issues += PluginJsonSchemaIssue(path, "值不在 enum 允许范围内。")
                }
            }

            val types = extractTypes(schema)
            if (types != null && types.none { matchesType(candidate, it) }) {
                issues += PluginJsonSchemaIssue(path, "值类型不符合 type「${types.joinToString("、")}」。")
                return issues
            }

            when (candidate) {
                is JsonObject -> {
                    val required = extractStringList(schema["required"]).orEmpty()
                    for (name in required) {
                        if (name !in candidate) {
                            issues += PluginJsonSchemaIssue("$path.$name", "缺少必填字段。")
                        }
                    }
                    val properties = (schema["properties"] as? JsonObject).orEmpty()
                    val rejectsAdditional = (schema["additionalProperties"] as? JsonPrimitive)?.booleanOrNull == false
                    for (name in candidate.keys.sorted()) {
                        val childSchema = properties[name] as? JsonObject
                        if (childSchema != null) {
                            issues += validateValue(candidate.getValue(name), childSchema, "$path.$name")
                        } else if (rejectsAdditional) {
                            issues += PluginJsonSchemaIssue("$path.$name", "不允许额外字段。")
                        }
                    }
                }
                is JsonArray -> {
                    val minItems = extractNonNegativeInt(schema["minItems"])
                    val maxItems = extractNonNegativeInt(schema["maxItems"])
                    if (minItems != null && candidate.size < minItems) {
                        issues += PluginJsonSchemaIssue(path, "数组元素数量 ${candidate.size} 小于 minItems($minItems)。")
                    }
                    if (maxItems != null && candidate.size > maxItems) {
                        issues += PluginJsonSchemaIssue(path, "数组元素数量 ${candidate.size} 超过 maxItems($maxItems)。")
                    }
                    val itemSchema = schema["items"] as? JsonObject
                    if (itemSchema != null) {
                        candidate.forEachIndexed { idx, item ->
                            issues += validateValue(item, itemSchema, "$path[$idx]")
                        }
                    }
                }
                is JsonPrimitive -> {
                    if (candidate.isString) {
                        val len = candidate.content.length.toLong()
                        val minLength = extractNonNegativeInt(schema["minLength"])
                        val maxLength = extractNonNegativeInt(schema["maxLength"])
                        if (minLength != null && len < minLength) {
                            issues += PluginJsonSchemaIssue(path, "字符串长度 $len 小于 minLength($minLength)。")
                        }
                        if (maxLength != null && len > maxLength) {
                            issues += PluginJsonSchemaIssue(path, "字符串长度 $len 超过 maxLength($maxLength)。")
                        }
                    } else if (candidate !is JsonNull && candidate.booleanOrNull == null) {
                        val num = candidate.doubleOrNull
                        if (num != null && num.isFinite()) {
                            val minimum = extractFiniteDouble(schema["minimum"])
                            val maximum = extractFiniteDouble(schema["maximum"])
                            if (minimum != null && num < minimum) {
                                issues += PluginJsonSchemaIssue(path, "数值 $num 小于 minimum($minimum)。")
                            }
                            if (maximum != null && num > maximum) {
                                issues += PluginJsonSchemaIssue(path, "数值 $num 超过 maximum($maximum)。")
                            }
                        }
                    }
                }
            }
            return issues
        }

        private fun matchesType(value: JsonElement, type: String): Boolean = when (type) {
            "object" -> value is JsonObject
            "array" -> value is JsonArray
            "null" -> value is JsonNull
            "string" -> value is JsonPrimitive && value.isString
            "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
            "number" -> value is JsonPrimitive && !value.isString && value.booleanOrNull == null &&
                value.doubleOrNull?.isFinite() == true
            "integer" -> value is JsonPrimitive && !value.isString && value.booleanOrNull == null &&
                (value.longOrNull != null || (value.doubleOrNull?.let { it.isFinite() && it % 1.0 == 0.0 } == true))
            else -> false
        }

        private fun jsonValuesEqual(a: JsonElement, b: JsonElement): Boolean {
            if (a == b) return true
            if (a is JsonPrimitive && b is JsonPrimitive && !a.isString && !b.isString &&
                a.booleanOrNull == null && b.booleanOrNull == null
            ) {
                val da = a.doubleOrNull
                val db = b.doubleOrNull
                if (da != null && db != null && da.isFinite() && db.isFinite()) return da == db
            }
            return false
        }

        private fun extractTypes(obj: JsonObject): List<String>? = when (val raw = obj["type"]) {
            is JsonPrimitive -> if (raw.isString) listOf(raw.content) else null
            is JsonArray -> {
                val list = raw.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                if (list.size == raw.size) list else null
            }
            else -> null
        }

        private fun extractStringList(element: JsonElement?): List<String>? {
            val arr = element as? JsonArray ?: return null
            val list = arr.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            return if (list.size == arr.size) list else null
        }

        private fun extractNonNegativeInt(element: JsonElement?): Long? {
            val prim = element as? JsonPrimitive ?: return null
            if (prim.isString || prim.booleanOrNull != null) return null
            prim.longOrNull?.takeIf { it >= 0L }?.let { return it }
            return prim.doubleOrNull?.takeIf { it.isFinite() && it >= 0.0 && it % 1.0 == 0.0 }?.toLong()
        }

        private fun extractFiniteDouble(element: JsonElement?): Double? {
            val prim = element as? JsonPrimitive ?: return null
            if (prim.isString || prim.booleanOrNull != null) return null
            return prim.doubleOrNull?.takeIf { it.isFinite() }
        }
    }
}

internal val PluginJsonCodec: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

internal fun canonicalJsonString(element: JsonElement): String = when (element) {
    is JsonObject -> element.entries
        .sortedBy { it.key }
        .joinToString(prefix = "{", postfix = "}", separator = ",") { (k, v) ->
            "${Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(k))}:${canonicalJsonString(v)}"
        }
    is JsonArray -> element.joinToString(prefix = "[", postfix = "]", separator = ",") { canonicalJsonString(it) }
    is JsonPrimitive -> Json.encodeToString(JsonPrimitive.serializer(), element)
}
