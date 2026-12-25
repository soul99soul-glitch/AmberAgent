package app.amber.feature.recipe

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
internal data class RecipeV2(
    val schema: String, val name: String, val version: String, val description: String,
    val inputs: JsonObject, val steps: List<Step>, val outputs: JsonObject,
    val allow_remote: Boolean = false, val timeoutSeconds: Long = 600,
) {
    @Serializable
    data class Step(
        val id: String, val tool: String, val arguments: JsonObject = JsonObject(emptyMap()),
        val timeoutSeconds: Long? = null, val `when`: JsonElement? = null, val onError: String = "stop",
    )

    fun manifest(): RecipeManifest {
        require(schema == "amber.recipe.v2" && steps.size in 1..24 && timeoutSeconds in 1..3600)
        val declarations = blockInputs(inputs)
        val prior = mutableMapOf<String, JsonElement>()
        val sample = JsonObject(inputs.mapValues { JsonNull })
        val plan = steps.map { step ->
            require(step.onError in setOf("stop", "continue") && (step.timeoutSeconds ?: 600) in 1..600)
            val bindings = BlockBindings(sample, prior, validating = true)
            bindings.resolve(step.arguments)
            step.`when`?.let(bindings::matches)
            prior[step.id] = JsonNull
            RecipeStep(step.id, step.tool, step.arguments, timeoutSeconds = step.timeoutSeconds ?: 600,
                predicate = step.`when`, continueOnError = step.onError == "continue")
        }
        BlockBindings(sample, prior, validating = true).resolve(outputs)
        return RecipeManifest(2, name, description, version, timeoutSeconds = timeoutSeconds, inputs = declarations,
            steps = plan, bindings = outputs, allowRemote = allow_remote)
    }
}

internal fun blockInputs(types: JsonObject): List<RecipeInput> = types.map { (name, value) ->
    require(RECIPE_STEP_ID_REGEX.matches(name))
    val fields = value as? JsonObject
    require(fields == null || fields.keys.all { it == "type" || it == "default" })
    val type = (fields?.get("type") ?: value).jsonPrimitive.content
    require(type in setOf("string", "number", "boolean", "object", "array"))
    val fallback = fields?.get("default")
    require(fallback == null || accepts(type, fallback))
    RecipeInput(name, type, required = fallback == null, fallback = fallback)
}

private fun accepts(type: String, value: JsonElement) = when (type) {
    "string" -> value is JsonPrimitive && value.isString
    "number" -> value is JsonPrimitive && !value.isString && value.doubleOrNull?.isFinite() == true
    "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
    "object" -> value is JsonObject
    "array" -> value is JsonArray
    else -> false
}

internal fun normalizeBlockInputs(types: List<RecipeInput>, supplied: JsonObject): JsonObject {
    require(supplied.keys.all { key -> types.any { it.name == key } })
    return JsonObject(types.associate { input ->
        val value = requireNotNull(supplied[input.name] ?: input.fallback)
        require(accepts(input.type, value))
        input.name to value
    })
}

internal class BlockBindings(
    private val inputs: JsonObject,
    private val outputs: Map<String, JsonElement>,
    private val validating: Boolean = false,
) {
    private class Missing : IllegalArgumentException("missing_binding")

    fun resolve(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { resolve(it.value) })
        is JsonArray -> JsonArray(value.map(::resolve))
        is JsonPrimitive -> if (!value.isString) value else interpolate(value.content)
    }

    private fun interpolate(text: String): JsonElement {
        var offset = 0
        val result = StringBuilder()
        while (true) {
            val start = text.indexOf("\${", offset)
            if (start < 0) return JsonPrimitive(result.append(text.substring(offset)).toString())
            val end = text.indexOf('}', start + 2)
            require(end >= 0)
            val bound = lookup(text.substring(start + 2, end))
            if (start == 0 && end == text.lastIndex) return bound
            result.append(text, offset, start)
            result.append(if (bound is JsonPrimitive && bound.isString) bound.content else bound.toString())
            require(result.length <= MAX_RECIPE_MANIFEST_CHARS)
            offset = end + 1
        }
    }

    private fun lookup(path: String): JsonElement {
        val match = root.matchEntire(path) ?: error("invalid_binding")
        val (kind, name, tail) = match.destructured
        var value = if (kind == "input") requireNotNull(inputs[name]) else outputs[name]
            ?: if (validating) error("unknown_step") else throw Missing()
        var cursor = 0
        if (kind == "step") {
            require(tail.startsWith(".output"))
            cursor = ".output".length
        }
        while (cursor < tail.length) {
            val part = field.matchAt(tail, cursor) ?: error("invalid_path")
            cursor = part.range.last + 1
            if (validating) continue
            value = (if (part.value.startsWith('[')) {
                (value as? JsonArray)?.getOrNull(part.groupValues[2].toInt())
            } else (value as? JsonObject)?.get(part.groupValues[1])) ?: throw Missing()
        }
        return value
    }

    fun matches(condition: JsonElement): Boolean = try {
        when {
            condition is JsonObject && condition.keys == setOf("eq") -> {
                val pair = condition.getValue("eq").jsonArray
                require(pair.size == 2)
                resolve(pair[0]) == resolve(pair[1])
            }
            condition is JsonObject && condition.keys == setOf("nonEmpty") -> !empty(resolve(condition.getValue("nonEmpty")))
            else -> {
                val text = condition.jsonPrimitive.content
                require(text.startsWith("\${") && text.endsWith('}'))
                val v = lookup(text.substring(2, text.lastIndex))
                !empty(v) && v != JsonPrimitive(false) && !(v is JsonPrimitive && !v.isString && v.doubleOrNull == 0.0)
            }
        }
    } catch (_: Missing) { false }

    private fun empty(v: JsonElement) = when (v) {
        is JsonArray -> v.isEmpty()
        is JsonObject -> v.isEmpty()
        is JsonPrimitive -> v == JsonNull || v.content.isEmpty()
    }

    companion object {
        private val root = Regex("""(input|step)\.([A-Za-z_][A-Za-z0-9_-]*)(.*)""")
        private val field = Regex("""\.([A-Za-z_][A-Za-z0-9_-]*)|\[([0-9]+)]""")
    }
}
