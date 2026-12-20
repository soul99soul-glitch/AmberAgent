package app.amber.core.ai.generative

import kotlinx.serialization.json.*

/** Parse only the small expression language. The normal AST validator still enforces depth and cost. */
internal class GenUiExpression(
    private val source: String,
    private val data: Set<String>,
    private val computed: Set<String>,
) {
    private var pos = 0
    private var remaining = GenUiNativeContract.MAX_FORMULA_OPS

    fun parse(): JsonElement? = try {
        val result = expression(0, 0)
        skipSpaces()
        require(pos == source.length)
        // A top-level quoted literal must remain a literal when the snapshot is read again.
        if (result is JsonPrimitive && result.isString) call("if", listOf(JsonPrimitive(true), result, JsonPrimitive(false)))
        else result
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun skipSpaces() {
        while (source.getOrNull(pos)?.isWhitespace() == true) pos++
    }

    private fun take(token: String): Boolean {
        skipSpaces()
        if (!source.startsWith(token, pos)) return false
        pos += token.length
        return true
    }

    private fun call(name: String, args: List<JsonElement>): JsonObject {
        require(name in GenUiNativeContract.ALLOWED_FORMULA_FUNCTIONS)
        return buildJsonObject { put("fn", name); put("args", JsonArray(args)) }
    }

    private fun expression(minPrecedence: Int, depth: Int): JsonElement {
        require(depth <= GenUiNativeContract.MAX_FORMULA_OPS && remaining-- > 0)
        var left = when {
            take("-") -> call("sub", listOf(JsonPrimitive(0), expression(7, depth + 1)))
            take("!") -> call("not", listOf(expression(7, depth + 1)))
            take("(") -> expression(0, depth + 1).also { require(take(")")) }
            else -> atom(depth)
        }
        while (true) {
            skipSpaces()
            val op = operators.firstOrNull { source.startsWith(it.first, pos) } ?: break
            if (op.second < minPrecedence) break
            pos += op.first.length
            left = call(op.third, listOf(left, expression(op.second + 1, depth + 1)))
        }
        return left
    }

    private fun atom(depth: Int): JsonElement {
        val first = requireNotNull(source.getOrNull(pos))
        if (first == '\'' || first == '"') {
            pos++
            val value = StringBuilder()
            while (pos < source.length) {
                val c = source[pos++]
                if (c == first) return JsonPrimitive(value.toString())
                if (c != '\\') value.append(c)
                else {
                    val escaped = requireNotNull(source.getOrNull(pos++))
                    require(escaped == first || escaped == '\\')
                    value.append(escaped)
                }
            }
            throw IllegalArgumentException()
        }
        number.matchAt(source, pos)?.let {
            pos += it.value.length
            return JsonPrimitive(requireNotNull(it.value.toDoubleOrNull()?.takeIf(Double::isFinite)))
        }
        path.matchAt(source, pos)?.let {
            pos += it.value.length
            return buildJsonObject { put("ref", it.value) }
        }
        val name = requireNotNull(identifier.matchAt(source, pos)).value
        pos += name.length
        if (name == "true" || name == "false") return JsonPrimitive(name == "true")
        if (take("(")) {
            val args = mutableListOf<JsonElement>()
            do { args.add(expression(0, depth + 1)) } while (take(","))
            require(take(")"))
            return call(name, args)
        }
        require((name in data) xor (name in computed))
        return buildJsonObject { put("ref", if (name in data) "/data/$name" else "/computed/$name") }
    }

    private companion object {
        val identifier = Regex("[A-Za-z][A-Za-z0-9_]*")
        val path = Regex("/(?:data|computed)/[A-Za-z][A-Za-z0-9_-]*")
        val number = Regex("""(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?""")
        val operators = listOf(
            Triple("||", 1, "or"), Triple("&&", 2, "and"), Triple("==", 3, "eq"), Triple("!=", 3, "neq"),
            Triple(">=", 4, "gte"), Triple("<=", 4, "lte"), Triple(">", 4, "gt"), Triple("<", 4, "lt"),
            Triple("+", 5, "add"), Triple("-", 5, "sub"), Triple("*", 6, "mul"), Triple("/", 6, "div"),
        )
    }
}
