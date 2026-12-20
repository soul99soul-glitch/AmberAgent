package app.amber.core.ai.generative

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
import kotlinx.serialization.json.put
import kotlin.time.TimeSource

@Serializable
enum class GenUiSurfaceLifecycle {
    IDLE,
    OPEN,
    SEALED,
    FALLBACK,
    REBUILD_REQUIRED,
}

@Serializable
data class GenUiValidationOutcome(
    val snapshot: GenUiSurfaceSnapshot?,
    val fallbackText: String,
    val valid: Boolean,
    val degradedToFallback: Boolean,
    val diagnostics: GenUiValidationDiagnostics,
) {
    fun toJsonString(): String = GenUiNativeContract.json.encodeToString(this)
}

@Serializable
data class GenUiReducerState(
    val lifecycle: GenUiSurfaceLifecycle,
    val snapshot: GenUiSurfaceSnapshot?,
    val fallbackText: String,
    val nextExpectedSeq: Int,
    val isSealed: Boolean,
    val needsFullRebuild: Boolean,
    val diagnostics: GenUiValidationDiagnostics,
) {
    fun toJsonString(): String = GenUiNativeContract.json.encodeToString(this)
}

/**
 * Strict JSON duplicate-key and nesting scanner (blueprint §2.1 & §2.3).
 * Runs before kotlinx.serialization decoding so duplicate keys in objects,
 * forbidden prototype keys, or excessive nesting are rejected deterministically.
 */
internal object GenUiJsonSafetyScanner {
    const val MAX_JSON_NESTING = 24

    fun check(raw: String): String? {
        var i = 0
        val n = raw.length
        var unsafeKeyError: String? = null

        fun skipWs() {
            while (i < n && (raw[i] == ' ' || raw[i] == '\t' || raw[i] == '\n' || raw[i] == '\r')) {
                i++
            }
        }

        fun readString(): String? {
            if (i >= n || raw[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < n) {
                val c = raw[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (i >= n) return null
                    val esc = raw[i++]
                    when (esc) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > n) return null
                            val hex = raw.substring(i, i + 4)
                            val code = hex.toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> return null
                    }
                } else if (c.code < 0x20) {
                    return null
                } else {
                    sb.append(c)
                }
            }
            return null
        }

        fun parseValue(depth: Int): String? {
            if (depth > MAX_JSON_NESTING) return "json_nesting_exceeded"
            skipWs()
            if (i >= n) return "json_unexpected_eof"
            return when (raw[i]) {
                '{' -> {
                    i++
                    skipWs()
                    val seenKeys = HashSet<String>()
                    if (i < n && raw[i] == '}') {
                        i++
                        return null
                    }
                    while (true) {
                        skipWs()
                        val key = readString() ?: return "json_invalid_key"
                        if (key in GenUiNativeContract.FORBIDDEN_KEYS) {
                            unsafeKeyError = unsafeKeyError ?: "forbidden_prototype_key"
                        }
                        if (!seenKeys.add(key)) {
                            unsafeKeyError = unsafeKeyError ?: "duplicate_json_key"
                        }
                        skipWs()
                        if (i >= n || raw[i] != ':') return "json_expected_colon"
                        i++
                        val err = parseValue(depth + 1)
                        if (err != null) return err
                        skipWs()
                        if (i >= n) return "json_unexpected_eof"
                        when (raw[i]) {
                            ',' -> i++
                            '}' -> {
                                i++
                                return null
                            }
                            else -> return "json_expected_comma_or_brace"
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    null
                }
                '[' -> {
                    i++
                    skipWs()
                    if (i < n && raw[i] == ']') {
                        i++
                        return null
                    }
                    while (true) {
                        val err = parseValue(depth + 1)
                        if (err != null) return err
                        skipWs()
                        if (i >= n) return "json_unexpected_eof"
                        when (raw[i]) {
                            ',' -> i++
                            ']' -> {
                                i++
                                return null
                            }
                            else -> return "json_expected_comma_or_bracket"
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    null
                }
                '"' -> if (readString() != null) null else "json_invalid_string"
                't' -> if (raw.startsWith("true", i)) { i += 4; null } else "json_invalid_literal"
                'f' -> if (raw.startsWith("false", i)) { i += 5; null } else "json_invalid_literal"
                'n' -> if (raw.startsWith("null", i)) { i += 4; null } else "json_invalid_literal"
                '-', in '0'..'9' -> {
                    val start = i
                    if (raw[i] == '-') i++
                    if (i >= n || raw[i] !in '0'..'9') return "json_invalid_number"
                    if (raw[i] == '0') {
                        i++
                    } else {
                        while (i < n && raw[i] in '0'..'9') i++
                    }
                    if (i < n && raw[i] == '.') {
                        i++
                        if (i >= n || raw[i] !in '0'..'9') return "json_invalid_number"
                        while (i < n && raw[i] in '0'..'9') i++
                    }
                    if (i < n && (raw[i] == 'e' || raw[i] == 'E')) {
                        i++
                        if (i < n && (raw[i] == '+' || raw[i] == '-')) i++
                        if (i >= n || raw[i] !in '0'..'9') return "json_invalid_number"
                        while (i < n && raw[i] in '0'..'9') i++
                    }
                    val token = raw.substring(start, i)
                    val d = token.toDoubleOrNull()
                    if (d == null || !d.isFinite()) "json_non_finite_number" else null
                }
                else -> "json_unexpected_token"
            }
        }

        val err = parseValue(0)
        if (err != null) return err
        skipWs()
        return if (i == n) unsafeKeyError else "json_trailing_content"
    }
}

/**
 * Deterministic, idempotent validator and auto-fixer (blueprint §2.3).
 */
object GenUiValidator {
    private val FORBIDDEN_PERMISSION_FIELDS = setOf(
        "permission", "permissions", "privilege", "privileges", "script", "eval", "javascript", "autoExecute", "bypassApproval",
    )

    private val LIVE_FORBIDDEN_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""file://""", RegexOption.IGNORE_CASE) to "live_forbidden_file_scheme",
        Regex("""content://""", RegexOption.IGNORE_CASE) to "live_forbidden_content_scheme",
        Regex("""intent://""", RegexOption.IGNORE_CASE) to "live_forbidden_intent_scheme",
        Regex("""amber-full-html-resource://""", RegexOption.IGNORE_CASE) to "live_forbidden_remote_proxy",
        Regex("""\bwindow\.open\s*\(""", RegexOption.IGNORE_CASE) to "live_forbidden_popup",
        Regex("""\btarget\s*=\s*["']_blank["']""", RegexOption.IGNORE_CASE) to "live_forbidden_new_window",
        Regex("""<a\b[^>]*\bdownload(?:\s|=|>)""", RegexOption.IGNORE_CASE) to "live_forbidden_download",
        Regex("""<iframe\b|<object\b|<embed\b|<base\b""", RegexOption.IGNORE_CASE) to "live_forbidden_embed_or_base",
        Regex("""<form\b|<input\b[^>]*\btype\s*=\s*["']file["']""", RegexOption.IGNORE_CASE) to "live_forbidden_form",
        Regex("""<meta\b[^>]*http-equiv\s*=\s*["']?refresh\b""", RegexOption.IGNORE_CASE) to "live_forbidden_meta_refresh",
        Regex("""\bfetch\s*\(""", RegexOption.IGNORE_CASE) to "live_forbidden_fetch",
        Regex("""\bsendBeacon\b|@import\b""", RegexOption.IGNORE_CASE) to "live_forbidden_network",
        Regex("""\bXMLHttpRequest\b""", RegexOption.IGNORE_CASE) to "live_forbidden_xhr",
        Regex("""\bWebSocket\s*\(""", RegexOption.IGNORE_CASE) to "live_forbidden_websocket",
        Regex("""\bEventSource\s*\(""", RegexOption.IGNORE_CASE) to "live_forbidden_eventsource",
        Regex("""\bnavigator\.serviceWorker\b""", RegexOption.IGNORE_CASE) to "live_forbidden_service_worker",
        Regex("""\bnavigator\.geolocation\b""", RegexOption.IGNORE_CASE) to "live_forbidden_geolocation",
        Regex("""\bgetUserMedia\s*\(""", RegexOption.IGNORE_CASE) to "live_forbidden_media_capture",
        Regex("""\bNotification\.requestPermission\b""", RegexOption.IGNORE_CASE) to "live_forbidden_notification",
        Regex("""\bmodulepreload\b""", RegexOption.IGNORE_CASE) to "live_forbidden_modulepreload",
        Regex("""\bjavascript\s*:""", RegexOption.IGNORE_CASE) to "live_forbidden_javascript_url",
        Regex("""<[a-zA-Z][^>]*\s+on[a-zA-Z]{2,24}\s*=""", RegexOption.IGNORE_CASE) to "live_forbidden_inline_event_attr",
    )

    private val LIVE_REMOTE_URL_REGEX = Regex(
        """(?i)(?:https?|wss?|ftp)://(?!amberagent\.local/(?:full-html|guizang)/(?:motion|lucide|three|vchart)\.min\.js\b)[^\s"'<>`)]+""",
    )

    fun validateAndAutoFix(
        snapshot: GenUiSurfaceSnapshot,
        isSealed: Boolean,
        byteCount: Int = 0,
        maxLiveChars: Int = GenUiNativeContract.DEFAULT_MAX_LIVE_CHARS,
    ): GenUiValidationOutcome {
        val mark = TimeSource.Monotonic.markNow()
        val codes = mutableListOf<String>()
        var fixCount = 0

        val fallback = snapshot.fallback.trim()
        if (fallback.isEmpty()) {
            return degrade(
                fallback = "界面暂不可用。",
                codes = listOf("missing_fallback"),
                byteCount = byteCount,
                fixCount = 0,
                elapsedMs = mark.elapsedNow().inWholeMilliseconds,
            )
        }
        if (snapshot.v != GenUiNativeContract.PROTOCOL_VERSION) {
            return degrade(
                fallback = fallback,
                codes = listOf("unsupported_version"),
                byteCount = byteCount,
                fixCount = 0,
                elapsedMs = mark.elapsedNow().inWholeMilliseconds,
            )
        }
        if (snapshot.mode == GenUiNativeContract.MODE_LIVE) {
            return validateLiveSnapshot(
                snapshot = snapshot,
                fallback = fallback,
                isSealed = isSealed,
                byteCount = byteCount,
                maxLiveChars = maxLiveChars,
                mark = mark,
            )
        }
        if (snapshot.mode != GenUiNativeContract.MODE_NATIVE) {
            return degrade(
                fallback = fallback,
                codes = listOf("unsupported_mode"),
                byteCount = byteCount,
                fixCount = 0,
                elapsedMs = mark.elapsedNow().inWholeMilliseconds,
            )
        }
        if (snapshot.root != GenUiNativeContract.ROOT_NODE_ID) {
            return degrade(
                fallback = fallback,
                codes = listOf("invalid_root_id"),
                byteCount = byteCount,
                fixCount = 0,
                elapsedMs = mark.elapsedNow().inWholeMilliseconds,
            )
        }
        if (snapshot.nodes.size > GenUiNativeContract.MAX_NODES) {
            return degrade(
                fallback = fallback,
                codes = listOf("max_nodes_exceeded"),
                byteCount = byteCount,
                fixCount = 0,
                elapsedMs = mark.elapsedNow().inWholeMilliseconds,
            )
        }

        // Check forbidden keys or permission fields in data/computed/nodes
        for (key in snapshot.data.keys) {
            if (!GenUiNativeContract.isValidIdentifier(key) || key in FORBIDDEN_PERMISSION_FIELDS) {
                return degrade(fallback, listOf("invalid_data_key"), byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
            }
        }
        val formulas = linkedMapOf<String, JsonElement>()
        for ((key, expr) in snapshot.computed) {
            if (!GenUiNativeContract.isValidIdentifier(key) || key in FORBIDDEN_PERMISSION_FIELDS) {
                return degrade(fallback, listOf("invalid_computed_key"), byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
            }
            val ast = GenUiFormulaEngine.compile(expr, snapshot.data.keys, snapshot.computed.keys)
            val err = ast?.let { GenUiFormulaEngine.validateFormula(it) }
            if (ast == null || err != null) {
                codes.add(err ?: "invalid_expression")
                fixCount++
                formulas[key] = JsonNull // deterministic error on this key, including after reload
            } else formulas[key] = ast
        }
        if (GenUiFormulaEngine.hasCycle(formulas)) {
            return degrade(fallback, listOf("computed_cycle"), byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
        }

        val cleanedNodes = LinkedHashMap<String, JsonObject>(snapshot.nodes.size)
        for ((nodeId, rawNode) in snapshot.nodes) {
            if (!GenUiNativeContract.isValidIdentifier(nodeId)) {
                return degrade(fallback, listOf("invalid_node_id"), byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
            }
            if (rawNode.keys.any { it in GenUiNativeContract.FORBIDDEN_KEYS || it in FORBIDDEN_PERMISSION_FIELDS }) {
                return degrade(fallback, listOf("forbidden_node_field"), byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
            }
            val typeStr = (rawNode["type"] as? JsonPrimitive)?.contentOrNull
            val primitive = GenUiPrimitiveType.fromWireName(typeStr)
            if (primitive == null) {
                if (nodeId == snapshot.root) {
                    return degrade(fallback, listOf("unknown_node_type"), byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
                }
                // §2.3: unknown display-like node with plain text converts to Text; unknown input degrades
                val hasInputMarkers = rawNode.containsKey("bind") || rawNode.containsKey("action") ||
                    rawNode.containsKey("options") || rawNode.containsKey("min") || rawNode.containsKey("max")
                val plainText = (rawNode["text"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: (rawNode["label"] as? JsonPrimitive)?.contentOrNull?.trim()
                if (!hasInputMarkers && !plainText.isNullOrEmpty()) {
                    cleanedNodes[nodeId] = buildJsonObject {
                        put("type", GenUiPrimitiveType.TEXT.wireName)
                        put("text", plainText)
                    }
                    codes.add("converted_unknown_display_to_text")
                    fixCount++
                } else {
                    codes.add("pruned_unknown_node")
                    fixCount++
                }
                continue
            }

            val normalized = normalizeNode(
                nodeId = nodeId,
                primitive = primitive,
                rawNode = rawNode,
                data = snapshot.data,
                computed = snapshot.computed,
                isSealed = isSealed,
                codes = codes,
                onFix = { fixCount++ },
            )
            if (normalized == null) {
                // A missing total on a confirmation form must still trigger the v2 binding repair path.
                val critical = primitive == GenUiPrimitiveType.METRIC && codes.lastOrNull() == "missing_bound_reference" &&
                    snapshot.nodes.values.any { (it["action"] as? JsonPrimitive)?.content == "submit" }
                if (nodeId != snapshot.root && !critical) {
                    codes.add("pruned_invalid_node")
                    fixCount++
                    continue
                }
                return degrade(
                    fallback, codes.ifEmpty { listOf("invalid_node") }, byteCount, fixCount,
                    mark.elapsedNow().inWholeMilliseconds,
                    bindingErrorDetail(codes.lastOrNull(), nodeId, rawNode, primitive.bindDirection),
                )
            }
            cleanedNodes[nodeId] = normalized
        }

        // Check root existence
        val rootNode = cleanedNodes[GenUiNativeContract.ROOT_NODE_ID]
        if (rootNode == null) {
            if (isSealed) {
                return degrade(fallback, listOf("missing_root"), byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
            }
            // During open/streaming before root arrives, empty nodes is valid preview state
            val cleanSnap = snapshot.copy(
                fallback = fallback,
                nodes = cleanedNodes,
                computed = formulas,
            )
            return GenUiValidationOutcome(
                snapshot = cleanSnap,
                fallbackText = fallback,
                valid = true,
                degradedToFallback = false,
                diagnostics = GenUiValidationDiagnostics(codes, byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds),
            )
        }

        // Structural validation: single parent, acyclic, depth <= 8, child deduplication
        val parentOf = HashMap<String, String>()
        val visiting = HashSet<String>()
        val reachable = LinkedHashSet<String>()

        fun traverse(nodeId: String, depth: Int): String? {
            if (depth > GenUiNativeContract.MAX_DEPTH) return "max_depth_exceeded"
            if (!visiting.add(nodeId)) return "tree_cycle_detected"
            reachable.add(nodeId)
            val node = cleanedNodes[nodeId]
            if (node != null) {
                val rawChildren = childIdsOf(node)
                val deduped = ArrayList<String>(rawChildren.size)
                val seenLocal = HashSet<String>()
                var mutated = false
                for (childId in rawChildren) {
                    if (!GenUiNativeContract.isValidIdentifier(childId)) {
                        codes.add("pruned_invalid_child_id")
                        fixCount++
                        mutated = true
                        continue
                    }
                    if (!seenLocal.add(childId)) {
                        codes.add("deduplicated_child_ref")
                        fixCount++
                        mutated = true
                        continue
                    }
                    if (!isSealed && childId !in cleanedNodes) {
                        mutated = true
                        continue
                    }
                    val existingParent = parentOf[childId]
                    if (existingParent != null && existingParent != nodeId) {
                        return "dual_parent_detected"
                    }
                    if (isSealed && childId !in cleanedNodes) {
                        // Missing decorative child ref pruned on seal
                        codes.add("pruned_missing_child_ref")
                        fixCount++
                        mutated = true
                        continue
                    }
                    parentOf[childId] = nodeId
                    deduped.add(childId)
                    if (childId in cleanedNodes) {
                        val subErr = traverse(childId, depth + 1)
                        if (subErr != null) return subErr
                    }
                }
                if (mutated) {
                    val repaired = replaceChildren(node, deduped, cleanedNodes.keys, isSealed)
                    if (isSealed && (repaired["type"] as? JsonPrimitive)?.contentOrNull == GenUiPrimitiveType.TABS.wireName &&
                        (repaired["tabs"] as? JsonArray).isNullOrEmpty()
                    ) {
                        return "missing_tabs"
                    }
                    cleanedNodes[nodeId] = repaired
                }
            }
            visiting.remove(nodeId)
            return null
        }

        val treeErr = traverse(GenUiNativeContract.ROOT_NODE_ID, depth = 1)
        if (treeErr != null) {
            return degrade(fallback, codes + treeErr, byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
        }

        // Prune orphan nodes on seal (§2.3)
        val finalNodes = if (isSealed) {
            val kept = LinkedHashMap<String, JsonObject>(reachable.size)
            for ((id, node) in cleanedNodes) {
                if (id in reachable) {
                    kept[id] = node
                } else {
                    codes.add("pruned_orphan_node")
                    fixCount++
                }
            }
            kept
        } else {
            cleanedNodes
        }

        if (isSealed) {
            // Verify root container still has usable content
            val rootType = GenUiPrimitiveType.fromWireName((finalNodes[GenUiNativeContract.ROOT_NODE_ID]?.get("type") as? JsonPrimitive)?.contentOrNull)
            if (rootType != null && rootType.isContainer) {
                val rootChildren = childIdsOf(finalNodes[GenUiNativeContract.ROOT_NODE_ID]!!)
                val rootTitle = (finalNodes[GenUiNativeContract.ROOT_NODE_ID]?.get("title") as? JsonPrimitive)?.contentOrNull?.trim()
                if (rootChildren.isEmpty() && rootTitle.isNullOrEmpty()) {
                    return degrade(fallback, codes + "empty_root_container", byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
                }
            }
        }

        val clampedHeight = snapshot.initialHeight?.coerceIn(80, 1200)
        val clampedRatio = snapshot.aspectRatio?.takeIf { it.isFinite() && it in 0.25..4.0 }
        if (clampedHeight != snapshot.initialHeight) { codes.add("clamped_initialHeight"); fixCount++ }
        if (clampedRatio != snapshot.aspectRatio) { codes.add("defaulted_aspectRatio"); fixCount++ }
        val finalSnapshot = snapshot.copy(
            fallback = fallback,
            initialHeight = clampedHeight,
            aspectRatio = clampedRatio,
            nodes = finalNodes,
            computed = formulas,
        )
        return GenUiValidationOutcome(
            snapshot = finalSnapshot,
            fallbackText = fallback,
            valid = true,
            degradedToFallback = false,
            diagnostics = GenUiValidationDiagnostics(
                codes = codes,
                byteCount = byteCount,
                fixCount = fixCount,
                elapsedMs = mark.elapsedNow().inWholeMilliseconds,
            ),
        )
    }

    private fun normalizeNode(
        nodeId: String,
        primitive: GenUiPrimitiveType,
        rawNode: JsonObject,
        data: Map<String, JsonElement>,
        computed: Map<String, JsonElement>,
        isSealed: Boolean,
        codes: MutableList<String>,
        onFix: () -> Unit,
    ): JsonObject? {
        val entries = LinkedHashMap<String, JsonElement>(rawNode)
        // Strip redundant id inside node value to keep canonical representation idempotent
        if (entries.remove("id") != null) {
            onFix()
        }

        fun cleanVisuals(target: MutableMap<String, JsonElement>) {
            for ((key, allowed) in GenUiNativeContract.VISUAL_OPTIONS) {
                if (key in target && (target[key] as? JsonPrimitive)?.contentOrNull !in allowed) {
                    target.remove(key)
                    codes.add("defaulted_$key")
                    onFix()
                }
            }
        }
        cleanVisuals(entries)
        for (key in listOf("options", "items")) {
            val list = entries[key] as? JsonArray ?: continue
            entries[key] = JsonArray(list.map { if (it is JsonObject) JsonObject(it.toMutableMap().also(::cleanVisuals)) else it })
        }
        for (key in listOf("visibleWhen", "disabledWhen")) {
            val expr = entries[key] ?: continue
            val ast = GenUiFormulaEngine.compile(expr, data.keys, computed.keys)
            if (nodeId == GenUiNativeContract.ROOT_NODE_ID || ast == null ||
                !GenUiFormulaEngine.validCondition(ast, data.keys, computed.keys)) {
                entries.remove(key)
                codes.add("defaulted_$key")
                onFix()
            } else entries[key] = ast
        }
        if ("aspectRatio" in entries && (entries["aspectRatio"] as? JsonPrimitive)?.doubleOrNull?.let { it in 0.25..4.0 } != true) {
            entries.remove("aspectRatio")
            codes.add("defaulted_aspectRatio")
            onFix()
        }
        if (!primitive.hasChildren) entries.remove("children")
        if (primitive != GenUiPrimitiveType.TABS) entries.remove("tabs")
        // Resolve shorthand only when the final data model identifies one allowed target.
        var bind = (entries["bind"] as? JsonPrimitive)?.contentOrNull
        if (bind != null && primitive.bindDirection != GenUiBindDirection.NONE) {
            val key = bind.removePrefix("/data/")
            if (GenUiNativeContract.isValidIdentifier(key)) {
                val bare = bind == key
                val inData = key in data
                val inComputed = key in computed
                if (bare && inData && inComputed) {
                    codes.add("ambiguous_bound_reference")
                    return null
                }
                val normalized = when {
                    bare && inData -> "/data/$key"
                    !inData && inComputed && primitive.bindDirection == GenUiBindDirection.READ_ONLY -> "/computed/$key"
                    else -> bind
                }
                if (normalized != bind) {
                    entries["bind"] = JsonPrimitive(normalized)
                    bind = normalized
                    onFix()
                }
            }
        }

        // Validate bind path if present
        if (bind != null) {
            val validBind = when (primitive.bindDirection) {
                GenUiBindDirection.NONE -> false
                GenUiBindDirection.READ_WRITE -> isValidDataPath(bind)
                GenUiBindDirection.READ_ONLY -> isValidDataPath(bind) || isValidComputedPath(bind)
            }
            if (!validBind) {
                codes.add("invalid_bind_path")
                return null
            }
            if (isSealed) {
                val exists = when {
                    bind.startsWith("/data/") -> bind.removePrefix("/data/") in data
                    bind.startsWith("/computed/") -> bind.removePrefix("/computed/") in computed
                    else -> false
                }
                if (!exists) {
                    if (primitive == GenUiPrimitiveType.CHART_BASIC) {
                        // Broken chart without bound data degrades to Text summary (§2.3)
                        val label = (entries["label"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        codes.add("degraded_chart_to_text")
                        onFix()
                        return buildJsonObject {
                            put("type", GenUiPrimitiveType.TEXT.wireName)
                            put("text", if (label.isNotEmpty()) "$label：暂无图表数据" else "暂无图表数据")
                        }
                    }
                    if (primitive.isInput || primitive == GenUiPrimitiveType.PROGRESS || primitive == GenUiPrimitiveType.METRIC ||
                        primitive == GenUiPrimitiveType.COMPARE_TABLE || primitive == GenUiPrimitiveType.TIMELINE
                    ) {
                        codes.add("missing_bound_reference")
                        return null
                    }
                }
            }
        } else {
            // Controls that require bind on seal
            if (isSealed && (primitive.isInput || primitive == GenUiPrimitiveType.PROGRESS || primitive == GenUiPrimitiveType.METRIC ||
                    primitive == GenUiPrimitiveType.CHART_BASIC ||
                    primitive == GenUiPrimitiveType.COMPARE_TABLE ||
                    primitive == GenUiPrimitiveType.TIMELINE)
            ) {
                codes.add("missing_required_bind")
                return null
            }
        }

        when (primitive) {
            GenUiPrimitiveType.TEXT -> if (bind == null && (entries["text"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()) {
                codes.add("empty_text")
                return null
            }
            GenUiPrimitiveType.PROGRESS -> {
                val max = (entries["max"] as? JsonPrimitive)?.doubleOrNull
                if (max == null || !max.isFinite() || max <= 0) {
                    if ("max" in entries) { codes.add("defaulted_max"); onFix() }
                    entries["max"] = JsonPrimitive(100)
                }
                if ((entries["style"] as? JsonPrimitive)?.content !in setOf("bar", "ring")) {
                    if ("style" in entries) { codes.add("defaulted_style"); onFix() }
                    entries["style"] = JsonPrimitive("bar")
                }
            }
            GenUiPrimitiveType.BADGE_ROW -> if (bind == null && (entries["items"] as? JsonArray).isNullOrEmpty()) {
                codes.add("missing_items")
                return null
            }
            GenUiPrimitiveType.MEDIA_IMAGE -> {
                val ref = (entries["mediaRef"] as? JsonPrimitive)?.contentOrNull
                if (ref != null && !Regex("[a-zA-Z0-9_-]{1,80}").matches(ref)) {
                    entries.remove("mediaRef")
                    codes.add("defaulted_mediaRef")
                    onFix()
                }
                if (bind == null && "mediaRef" !in entries && "caption" !in entries) {
                    codes.add("missing_media")
                    return null
                }
            }
            GenUiPrimitiveType.GRID -> {
                val cols = (entries["columns"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                if (cols == null) {
                    if ("columns" in entries) codes.add("defaulted_columns")
                    entries["columns"] = JsonPrimitive(2)
                    onFix()
                } else if (cols !in 1..3) {
                    entries["columns"] = JsonPrimitive(cols.coerceIn(1, 3))
                    codes.add("clamped_grid_columns")
                    onFix()
                }
            }
            GenUiPrimitiveType.STACK -> {
                val axis = (entries["axis"] as? JsonPrimitive)?.contentOrNull
                if (axis == null || (axis != "vertical" && axis != "horizontal")) {
                    entries["axis"] = JsonPrimitive("vertical")
                    if (axis != null) codes.add("defaulted_stack_axis")
                    onFix()
                }
            }
            GenUiPrimitiveType.STEPPER, GenUiPrimitiveType.SLIDER -> {
                val minVal = (entries["min"] as? JsonPrimitive)?.doubleOrNull
                val maxVal = (entries["max"] as? JsonPrimitive)?.doubleOrNull
                val stepVal = (entries["step"] as? JsonPrimitive)?.doubleOrNull
                if (primitive == GenUiPrimitiveType.STEPPER && stepVal == null) entries["step"] = JsonPrimitive(1)
                if (minVal == null || maxVal == null || !minVal.isFinite() || !maxVal.isFinite() || maxVal <= minVal) {
                    codes.add("invalid_slider_range")
                    return null
                }
                if (stepVal != null && (!stepVal.isFinite() || stepVal <= 0.0)) {
                    codes.add("invalid_slider_step")
                    return null
                }
            }
            GenUiPrimitiveType.FILTER_CHIPS, GenUiPrimitiveType.PICKER, GenUiPrimitiveType.CHECKLIST -> {
                val options = entries["options"] as? JsonArray
                if (options == null || options.isEmpty()) {
                    codes.add("missing_options")
                    return null
                }
                val seenOptionIds = HashSet<String>()
                for (opt in options) {
                    val obj = opt as? JsonObject ?: run {
                        codes.add("invalid_option_entry")
                        return null
                    }
                    val optId = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim()
                    val optLabel = (obj["label"] as? JsonPrimitive)?.contentOrNull?.trim()
                    if (optId.isNullOrEmpty() || optLabel.isNullOrEmpty() || !seenOptionIds.add(optId)) {
                        codes.add("invalid_option_entry")
                        return null
                    }
                }
            }
            GenUiPrimitiveType.CHART_BASIC -> {
                val kind = (entries["kind"] as? JsonPrimitive)?.contentOrNull
                if (kind !in GenUiNativeContract.ALLOWED_CHART_KINDS) {
                    if ("kind" in entries) codes.add("defaulted_kind")
                    entries["kind"] = JsonPrimitive("bar")
                    onFix()
                }
                if (isSealed && bind != null && bind.startsWith("/data/")) {
                    val points = data[bind.removePrefix("/data/")] as? JsonArray
                    val validPoints = points != null && points.isNotEmpty() && points.all { pt ->
                        val o = pt as? JsonObject ?: return@all false
                        val y = (o["y"] as? JsonPrimitive)?.doubleOrNull
                            ?: (o["value"] as? JsonPrimitive)?.doubleOrNull
                        y != null && y.isFinite()
                    }
                    if (!validPoints) {
                        val summary = summarizeChartData(
                            label = (entries["label"] as? JsonPrimitive)?.contentOrNull,
                            bind = bind,
                            data = data,
                        )
                        codes.add("degraded_chart_to_text")
                        onFix()
                        return buildJsonObject {
                            put("type", GenUiPrimitiveType.TEXT.wireName)
                            put("text", summary)
                        }
                    }
                }
            }
            GenUiPrimitiveType.TABS -> {
                val tabs = entries["tabs"] as? JsonArray
                if (tabs == null || tabs.isEmpty()) {
                    codes.add("missing_tabs")
                    return null
                }
                for (tab in tabs) {
                    val obj = tab as? JsonObject ?: run {
                        codes.add("invalid_tab_entry")
                        return null
                    }
                    val tabId = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim()
                    val tabLabel = (obj["label"] as? JsonPrimitive)?.contentOrNull?.trim()
                    val child = (obj["child"] as? JsonPrimitive)?.contentOrNull?.trim()
                    if (tabId.isNullOrEmpty() || tabLabel.isNullOrEmpty() || child == null || !GenUiNativeContract.isValidIdentifier(child)) {
                        codes.add("invalid_tab_entry")
                        return null
                    }
                }
            }
            GenUiPrimitiveType.ACTION_BAR -> {
                val action = (entries["action"] as? JsonPrimitive)?.contentOrNull
                if (action == null || action !in GenUiNativeContract.ALLOWED_ACTIONS) {
                    codes.add("invalid_action_type")
                    return null
                }
                if (isSealed && action != "reset") {
                    val fields = entries["fields"] as? JsonArray
                    if (fields == null || fields.any { field ->
                            (field as? JsonPrimitive)?.takeIf { it.isString }?.content !in data
                        }) {
                        codes.add("invalid_action_field")
                        return null
                    }
                }
                val label = (entries["label"] as? JsonPrimitive)?.contentOrNull?.trim()
                if (label.isNullOrEmpty()) {
                    codes.add("missing_action_label")
                    return null
                }
            }
            else -> Unit
        }

        return JsonObject(entries)
    }

    private fun summarizeChartData(
        label: String?,
        bind: String?,
        data: Map<String, JsonElement>,
    ): String {
        val prefix = label?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it：" } ?: "数据摘要："
        val raw = bind?.takeIf { it.startsWith("/data/") }?.let { data[it.removePrefix("/data/")] } as? JsonArray
        if (raw == null || raw.isEmpty()) return "${prefix}暂无有效数据"
        val items = raw.take(6).mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val x = (obj["x"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["label"] as? JsonPrimitive)?.contentOrNull
                ?: return@mapNotNull null
            val y = (obj["y"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["value"] as? JsonPrimitive)?.contentOrNull
                ?: return@mapNotNull null
            "$x $y"
        }
        return if (items.isEmpty()) "${prefix}暂无有效数据" else prefix + items.joinToString(" · ")
    }

    private fun childIdsOf(node: JsonObject): List<String> {
        val type = GenUiPrimitiveType.fromWireName((node["type"] as? JsonPrimitive)?.contentOrNull)
        return if (type == GenUiPrimitiveType.TABS) {
            (node["tabs"] as? JsonArray)?.mapNotNull {
                ((it as? JsonObject)?.get("child") as? JsonPrimitive)?.contentOrNull
            }.orEmpty()
        } else {
            (node["children"] as? JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull
            }.orEmpty()
        }
    }

    private fun replaceChildren(
        node: JsonObject,
        dedupedChildren: List<String>,
        existingNodeIds: Set<String>,
        isSealed: Boolean,
    ): JsonObject {
        val type = GenUiPrimitiveType.fromWireName((node["type"] as? JsonPrimitive)?.contentOrNull)
        val entries = LinkedHashMap<String, JsonElement>(node)
        if (type == GenUiPrimitiveType.TABS) {
            val allowed = dedupedChildren.toSet()
            val seen = HashSet<String>()
            val filtered = buildJsonArray {
                (node["tabs"] as? JsonArray)?.forEach { el ->
                    val obj = el as? JsonObject ?: return@forEach
                    val child = (obj["child"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                    if (child in allowed && (!isSealed || child in existingNodeIds) && seen.add(child)) {
                        add(obj)
                    }
                }
            }
            entries["tabs"] = filtered
        } else {
            entries["children"] = buildJsonArray {
                for (id in dedupedChildren) add(JsonPrimitive(id))
            }
        }
        return JsonObject(entries)
    }

    private fun isValidDataPath(path: String): Boolean {
        if (!path.startsWith("/data/")) return false
        val rest = path.removePrefix("/data/")
        return !rest.contains('/') && GenUiNativeContract.isValidIdentifier(rest)
    }

    private fun isValidComputedPath(path: String): Boolean {
        if (!path.startsWith("/computed/")) return false
        val rest = path.removePrefix("/computed/")
        return !rest.contains('/') && GenUiNativeContract.isValidIdentifier(rest)
    }

    private fun bindingErrorDetail(
        code: String?,
        nodeId: String,
        node: JsonObject,
        direction: GenUiBindDirection,
    ): String? {
        val explanation = when (code) {
            "ambiguous_bound_reference" -> "The key exists in both data and computed. Use an explicit binding."
            "missing_bound_reference" -> "The binding does not resolve to a declared key."
            "invalid_bind_path" -> "The binding path is invalid."
            "missing_required_bind" -> "The node needs a binding."
            else -> return null
        }
        val path = (node["bind"] as? JsonPrimitive)?.contentOrNull?.take(96)
        val target = if (path == null) "nodes.$nodeId.bind" else "nodes.$nodeId.bind (\"$path\")"
        val hint = when (direction) {
            GenUiBindDirection.READ_WRITE -> "Use /data/<key> for an editable field."
            GenUiBindDirection.READ_ONLY -> "Use /data/<key> for a value or /computed/<key> for a formula result."
            GenUiBindDirection.NONE -> "Remove bind from this node."
        }
        return "$target: $explanation $hint"
    }

    private fun validateLiveSnapshot(
        snapshot: GenUiSurfaceSnapshot,
        fallback: String,
        isSealed: Boolean,
        byteCount: Int,
        maxLiveChars: Int,
        mark: TimeSource.Monotonic.ValueTimeMark,
    ): GenUiValidationOutcome {
        val codes = mutableListOf<String>()
        var fixCount = 0
        val effectiveCharCap = maxLiveChars.coerceIn(1_000, GenUiNativeContract.MAX_LIVE_BYTES)
        val clampedHeight = snapshot.initialHeight?.coerceIn(96, 720)
        val clampedRatio = snapshot.aspectRatio?.takeIf { it.isFinite() && it in 0.25..4.0 }
        if (clampedHeight != snapshot.initialHeight) { codes.add("clamped_initialHeight"); fixCount++ }
        if (clampedRatio != snapshot.aspectRatio) { codes.add("defaulted_aspectRatio"); fixCount++ }

        if (!isSealed) {
            // Live mode MUST never publish or execute half-received HTML before seal (§2.1).
            val skeleton = snapshot.copy(
                fallback = fallback,
                initialHeight = clampedHeight,
                aspectRatio = clampedRatio,
                nodes = emptyMap(),
                data = emptyMap(),
                computed = emptyMap(),
                live = buildJsonObject {},
            )
            return GenUiValidationOutcome(
                snapshot = skeleton,
                fallbackText = fallback,
                valid = true,
                degradedToFallback = false,
                diagnostics = GenUiValidationDiagnostics(codes, byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds),
            )
        }

        val liveObj = snapshot.live
            ?: return degrade(fallback, listOf("missing_live_payload"), byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)

        if (liveObj.keys.any { it != "html" && it != "runtime" }) {
            return degrade(fallback, listOf("invalid_live_keys"), byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
        }

        val rawHtml = (liveObj["html"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (rawHtml.isEmpty()) {
            return degrade(fallback, listOf("missing_live_html"), byteCount, fixCount, mark.elapsedNow().inWholeMilliseconds)
        }
        val htmlBytes = rawHtml.encodeToByteArray().size
        // Dual cap: maxWidgetCodeChars AND 64 KiB (§2.2). Bundled local runtimes do not count.
        if (rawHtml.length > effectiveCharCap) {
            return degrade(fallback, listOf("live_html_chars_exceeded"), byteCount.coerceAtLeast(htmlBytes), fixCount, mark.elapsedNow().inWholeMilliseconds)
        }
        if (htmlBytes > GenUiNativeContract.MAX_LIVE_BYTES) {
            return degrade(fallback, listOf("live_html_bytes_exceeded"), htmlBytes, fixCount, mark.elapsedNow().inWholeMilliseconds)
        }

        val runtimes = mutableListOf<String>()
        if ("runtime" in liveObj) {
            val rtArray = liveObj["runtime"] as? JsonArray
                ?: return degrade(fallback, listOf("invalid_live_runtime"), byteCount.coerceAtLeast(htmlBytes), fixCount, mark.elapsedNow().inWholeMilliseconds)
            val seen = LinkedHashSet<String>()
            for (el in rtArray) {
                val rt = (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase()
                    ?: return degrade(fallback, listOf("invalid_live_runtime_item"), byteCount.coerceAtLeast(htmlBytes), fixCount, mark.elapsedNow().inWholeMilliseconds)
                if (rt !in GenUiNativeContract.ALLOWED_LIVE_RUNTIMES) {
                    return degrade(fallback, listOf("unsupported_live_runtime"), byteCount.coerceAtLeast(htmlBytes), fixCount, mark.elapsedNow().inWholeMilliseconds)
                }
                if (seen.add(rt)) {
                    runtimes.add(rt)
                } else {
                    codes.add("deduplicated_live_runtime")
                    fixCount++
                }
            }
        }

        // Strict offline boundary & safety validation
        for ((regex, code) in LIVE_FORBIDDEN_PATTERNS) {
            if (regex.containsMatchIn(rawHtml)) {
                return degrade(fallback, listOf(code), byteCount.coerceAtLeast(htmlBytes), fixCount, mark.elapsedNow().inWholeMilliseconds)
            }
        }
        if (LIVE_REMOTE_URL_REGEX.containsMatchIn(rawHtml)) {
            return degrade(fallback, listOf("live_forbidden_remote_url"), byteCount.coerceAtLeast(htmlBytes), fixCount, mark.elapsedNow().inWholeMilliseconds)
        }

        val canonicalLive = buildJsonObject {
            put("html", rawHtml)
            if (runtimes.isNotEmpty()) {
                put("runtime", buildJsonArray { runtimes.forEach { add(JsonPrimitive(it)) } })
            }
        }
        val finalSnapshot = snapshot.copy(
            mode = GenUiNativeContract.MODE_LIVE,
            fallback = fallback,
            initialHeight = clampedHeight,
            aspectRatio = clampedRatio,
            nodes = emptyMap(),
            data = emptyMap(),
            computed = emptyMap(),
            live = canonicalLive,
        )
        return GenUiValidationOutcome(
            snapshot = finalSnapshot,
            fallbackText = fallback,
            valid = true,
            degradedToFallback = false,
            diagnostics = GenUiValidationDiagnostics(
                codes = codes,
                byteCount = byteCount.coerceAtLeast(htmlBytes),
                fixCount = fixCount,
                elapsedMs = mark.elapsedNow().inWholeMilliseconds,
            ),
        )
    }

    private fun degrade(
        fallback: String,
        codes: List<String>,
        byteCount: Int,
        fixCount: Int,
        elapsedMs: Long,
        detail: String? = null,
    ): GenUiValidationOutcome = GenUiValidationOutcome(
        snapshot = null,
        fallbackText = fallback,
        valid = false,
        degradedToFallback = true,
        diagnostics = GenUiValidationDiagnostics(
            codes = codes,
            byteCount = byteCount,
            fixCount = fixCount,
            elapsedMs = elapsedMs,
            detail = detail,
        ),
    )
}

/**
 * Streaming and incremental JSONL normalizer / reducer (blueprint §2.1 & §2.3).
 *
 * Guarantees:
 * - Cross-chunk UTF-8/CRLF normalization, strips leading BOM, accepts complete final line without trailing newline.
 * - Model-supplied `seq` is stripped from fence lines; host assigns monotonic `seq` starting from 0.
 * - Normalized events with explicit `seq` obey: same seq + same payload → ignore; same seq + different payload or gap → stop incremental and require rebuild.
 * - Cumulative prefix rewrite drops uncommitted preview and rebuilds from scratch.
 * - Every line/batch validates atomically on a working copy before publishing.
 * - `seal` locks the surface against further patches.
 * - Error / cancel / truncation withdraws unfinished interactive controls and degrades to `fallback`.
 */
class GenUiStreamReducer(
    private val surfaceId: String,
    private val sourceMessageId: String = "",
    private val sourceToolCallId: String? = null,
    private val revision: Int = 1,
    private val honorIncomingSeq: Boolean = false,
    private val maxLiveChars: Int = GenUiNativeContract.DEFAULT_MAX_LIVE_CHARS,
    private val allowLiveMode: Boolean = true,
) {
    private var rawAccumulatedText: String = ""
    private var processedOffset: Int = 0
    private var strippedBom: Boolean = false
    private var totalBytes: Int = 0

    private var lifecycle: GenUiSurfaceLifecycle = GenUiSurfaceLifecycle.IDLE
    private var nextSeq: Int = 0
    private val acceptedBySeq = LinkedHashMap<Int, String>()

    private var mode: String = GenUiNativeContract.MODE_NATIVE
    private var fallback: String = ""
    private var initialHeight: Int? = null
    private var aspectRatio: Double? = null
    private var nodes = LinkedHashMap<String, JsonObject>()
    private var data = LinkedHashMap<String, JsonElement>()
    private var computed = LinkedHashMap<String, JsonElement>()
    private var live = LinkedHashMap<String, JsonElement>()
    private var publishedSnapshot: GenUiSurfaceSnapshot? = null
    private val diagnosticCodes = mutableListOf<String>()
    private var fixCount: Int = 0

    fun currentState(): GenUiReducerState = GenUiReducerState(
        lifecycle = lifecycle,
        snapshot = publishedSnapshot,
        fallbackText = fallback.ifBlank { "界面暂不可用。" },
        nextExpectedSeq = nextSeq,
        isSealed = lifecycle == GenUiSurfaceLifecycle.SEALED,
        needsFullRebuild = lifecycle == GenUiSurfaceLifecycle.REBUILD_REQUIRED,
        diagnostics = GenUiValidationDiagnostics(
            codes = diagnosticCodes.toList(),
            byteCount = totalBytes,
            fixCount = fixCount,
            elapsedMs = 0,
        ),
    )

    /** Feed an incremental text chunk (arbitrary split boundaries, CRLF, BOM, UTF-8). */
    fun feedChunk(chunk: String): GenUiReducerState {
        if (chunk.isEmpty()) return currentState()
        return feedCumulativeText(rawAccumulatedText + chunk)
    }

    /**
     * Feed cumulative fence body text. Handles idempotent duplicate prefix deliveries
     * and full prefix rewrites (discards uncommitted preview and rebuilds from scratch).
     */
    fun feedCumulativeText(cumulativeRaw: String): GenUiReducerState {
        val normalized = normalizeNewlinesAndBom(cumulativeRaw)
        if (normalized == rawAccumulatedText) {
            return currentState()
        }
        if (!normalized.startsWith(rawAccumulatedText)) {
            // Prefix rewrite: drop uncommitted preview and rebuild cleanly from new prefix
            resetInternal()
            diagnosticCodes.add("prefix_rewrite_rebuild")
        }
        rawAccumulatedText = normalized
        processAvailableCompleteLines()
        return currentState()
    }

    /**
     * Finalize the stream.
     * - If `succeeded == true`: processes any remaining complete final line without trailing newline;
     *   if sealed, validates & autoFixes; if unsealed/truncated, degrades to `fallback`.
     * - If `succeeded == false` (error/cancel): withdraws unfinished interactive controls and returns `fallback`.
     */
    fun finish(succeeded: Boolean): GenUiReducerState {
        if (!succeeded) {
            lifecycle = GenUiSurfaceLifecycle.FALLBACK
            publishedSnapshot = null
            diagnosticCodes.add("stream_aborted_fallback")
            return currentState()
        }
        if (processedOffset < rawAccumulatedText.length && lifecycle != GenUiSurfaceLifecycle.REBUILD_REQUIRED) {
            val remainder = rawAccumulatedText.substring(processedOffset)
            processedOffset = rawAccumulatedText.length
            applyLine(remainder)
        }
        if (lifecycle != GenUiSurfaceLifecycle.SEALED || publishedSnapshot == null) {
            // Unsealed or truncated stream must withdraw interactive controls and degrade to fallback
            lifecycle = GenUiSurfaceLifecycle.FALLBACK
            publishedSnapshot = null
            diagnosticCodes.add("unsealed_stream_fallback")
        }
        return currentState()
    }

    /** Rebuild deterministically from a complete JSONL source text. */
    fun rebuildFromFullText(fullText: String, succeeded: Boolean = true): GenUiReducerState {
        resetInternal()
        feedCumulativeText(fullText)
        return finish(succeeded)
    }

    /** Apply one normalized event line directly (used by replay & sequence tests). */
    fun applyNormalizedLine(line: String): GenUiReducerState {
        val cleaned = normalizeNewlinesAndBom(line).trimEnd('\n')
        if (cleaned.isNotBlank()) {
            applyLine(cleaned)
        }
        return currentState()
    }

    private fun resetInternal() {
        rawAccumulatedText = ""
        processedOffset = 0
        strippedBom = false
        totalBytes = 0
        lifecycle = GenUiSurfaceLifecycle.IDLE
        nextSeq = 0
        acceptedBySeq.clear()
        mode = GenUiNativeContract.MODE_NATIVE
        fallback = ""
        initialHeight = null
        aspectRatio = null
        nodes.clear()
        data.clear()
        computed.clear()
        live.clear()
        publishedSnapshot = null
        diagnosticCodes.clear()
        fixCount = 0
    }

    private fun normalizeNewlinesAndBom(input: String): String {
        var text = input
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1)
            strippedBom = true
        }
        return text.replace("\r\n", "\n").replace("\r", "\n")
    }

    private fun processAvailableCompleteLines() {
        while (processedOffset < rawAccumulatedText.length) {
            val newlineIdx = rawAccumulatedText.indexOf('\n', startIndex = processedOffset)
            if (newlineIdx < 0) break
            val line = rawAccumulatedText.substring(processedOffset, newlineIdx)
            processedOffset = newlineIdx + 1
            applyLine(line, hasNewline = true)
        }
    }

    private fun applyLine(rawLine: String, hasNewline: Boolean = false) {
        if (lifecycle == GenUiSurfaceLifecycle.REBUILD_REQUIRED) return
        val lineBytes = rawLine.encodeToByteArray().size
        // Live mode allows a single JSONL line up to total budget (64 KiB) for complete HTML (§2.2).
        val lineLimit = if (mode == GenUiNativeContract.MODE_LIVE) GenUiNativeContract.MAX_LIVE_BYTES else GenUiNativeContract.MAX_LINE_BYTES
        val totalLimit = if (mode == GenUiNativeContract.MODE_LIVE) GenUiNativeContract.MAX_LIVE_BYTES else GenUiNativeContract.MAX_NATIVE_BYTES
        if (lineBytes > lineLimit) {
            requireRebuild("line_bytes_exceeded")
            return
        }
        totalBytes += lineBytes + if (hasNewline) 1 else 0
        if (totalBytes > totalLimit) {
            requireRebuild("total_bytes_exceeded")
            return
        }
        val line = rawLine.trim()
        if (line.isEmpty()) return
        val scanErr = GenUiJsonSafetyScanner.check(line)
        if (scanErr != null) {
            // A well-formed but unsafe batch rolls back. A broken physical line cannot
            // be skipped and followed by a seal, because its operation is unknown.
            when (scanErr) {
                "duplicate_json_key", "forbidden_prototype_key" -> diagnosticCodes.add(scanErr)
                else -> requireRebuild(scanErr)
            }
            return
        }
        val obj = runCatching { GenUiNativeContract.json.parseToJsonElement(line) as? JsonObject }.getOrNull()
            ?: run {
                requireRebuild("invalid_json_object")
                return
            }

        // Sequence discipline (§2.1)
        val effectiveSeq: Int
        val canonicalBody: String
        if (honorIncomingSeq) {
            val incomingSeq = (obj["seq"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                ?: run {
                    requireRebuild("invalid_seq")
                    return
                }
            val withoutSeq = JsonObject(obj.filterKeys { it != "seq" })
            canonicalBody = withoutSeq.toString()
            val previous = acceptedBySeq[incomingSeq]
            if (previous != null) {
                if (previous == canonicalBody) {
                    // Replay of identical seq + identical content → ignore idempotently
                    diagnosticCodes.add("ignored_duplicate_seq")
                    return
                } else {
                    // Conflicting payload at same seq → stop incremental and require full rebuild
                    requireRebuild("seq_conflict_rebuild_required")
                    return
                }
            }
            if (incomingSeq != nextSeq) {
                // Gap / out-of-order seq → stop incremental and require full rebuild
                requireRebuild("seq_gap_rebuild_required")
                return
            }
            effectiveSeq = incomingSeq
        } else {
            // Strip any model-supplied seq; host assigns monotonic seq from 0
            val stripped = JsonObject(obj.filterKeys { it != "seq" })
            canonicalBody = stripped.toString()
            effectiveSeq = nextSeq
        }

        // Reject any patches after seal (§2.1)
        if (lifecycle == GenUiSurfaceLifecycle.SEALED) {
            diagnosticCodes.add("patch_after_seal_rejected")
            return
        }

        val op = (obj["op"] as? JsonPrimitive)?.contentOrNull
            ?: run {
                diagnosticCodes.add("missing_op")
                return
            }

        when (op) {
            "open" -> {
                if (lifecycle != GenUiSurfaceLifecycle.IDLE) {
                    diagnosticCodes.add("duplicate_open_rejected")
                    return
                }
                val version = (obj["v"] as? JsonPrimitive)?.intOrNull
                if (version != GenUiNativeContract.PROTOCOL_VERSION) {
                    diagnosticCodes.add("unsupported_version")
                    return
                }
                val openMode = (obj["mode"] as? JsonPrimitive)?.contentOrNull
                val isSupportedMode = openMode == GenUiNativeContract.MODE_NATIVE ||
                    (openMode == GenUiNativeContract.MODE_LIVE && allowLiveMode)
                if (!isSupportedMode) {
                    diagnosticCodes.add(if (openMode == GenUiNativeContract.MODE_LIVE) "live_mode_disabled" else "unsupported_mode")
                    return
                }
                val openFallback = (obj["fallback"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                if (openFallback.isNullOrEmpty()) {
                    diagnosticCodes.add("missing_fallback")
                    return
                }
                val rootOverride = (obj["root"] as? JsonPrimitive)?.contentOrNull
                if (rootOverride != null && rootOverride != GenUiNativeContract.ROOT_NODE_ID) {
                    diagnosticCodes.add("invalid_root_id")
                    return
                }
                val h = (obj["initialHeight"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                val ar = (obj["aspectRatio"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }
                if ("initialHeight" in obj && h == null) { diagnosticCodes.add("defaulted_initialHeight"); fixCount++ }
                if ("aspectRatio" in obj && ar == null) { diagnosticCodes.add("defaulted_aspectRatio"); fixCount++ }

                mode = openMode
                fallback = openFallback
                initialHeight = h
                aspectRatio = ar
                nodes.clear()
                data.clear()
                computed.clear()
                live.clear()
                lifecycle = GenUiSurfaceLifecycle.OPEN
                acceptedBySeq[effectiveSeq] = canonicalBody
                nextSeq = effectiveSeq + 1
                publishedSnapshot = buildWorkingSnapshot(
                    currentNodes = nodes,
                    currentData = data,
                    currentComputed = computed,
                    currentLive = if (mode == GenUiNativeContract.MODE_LIVE) emptyMap() else null,
                )
            }

            "patch" -> {
                if (lifecycle != GenUiSurfaceLifecycle.OPEN) {
                    diagnosticCodes.add("patch_before_open_rejected")
                    return
                }
                val opsArray = obj["ops"] as? JsonArray
                    ?: run {
                        diagnosticCodes.add("missing_patch_ops")
                        return
                    }
                if (opsArray.isEmpty() || opsArray.size > GenUiNativeContract.MAX_PATCH_OPS) {
                    diagnosticCodes.add("patch_ops_limit_violated")
                    return
                }
                if (mode == GenUiNativeContract.MODE_LIVE) {
                    // Live mode strictly allows ONLY whole-item `add /live/html` and `add /live/runtime` (§2.1).
                    val draftLive = LinkedHashMap<String, JsonElement>(live)
                    for (opEl in opsArray) {
                        val patchObj = opEl as? JsonObject ?: run {
                            diagnosticCodes.add("invalid_patch_entry")
                            return
                        }
                        val patchErr = applyLivePatchOp(patchObj, draftLive)
                        if (patchErr != null) {
                            diagnosticCodes.add(patchErr)
                            return // Atomic rollback
                        }
                    }
                    live = draftLive
                    // Never publish unsealed live HTML; keep skeleton until `seal` validates atomically.
                    publishedSnapshot = buildWorkingSnapshot(
                        currentNodes = emptyMap(),
                        currentData = emptyMap(),
                        currentComputed = emptyMap(),
                        currentLive = emptyMap(),
                    )
                    acceptedBySeq[effectiveSeq] = canonicalBody
                    nextSeq = effectiveSeq + 1
                    return
                }
                // Copy-on-write atomic batch validation (§2.1)
                val draftNodes = LinkedHashMap<String, JsonObject>(nodes)
                val draftData = LinkedHashMap<String, JsonElement>(data)
                val draftComputed = LinkedHashMap<String, JsonElement>(computed)

                for (opEl in opsArray) {
                    val patchObj = opEl as? JsonObject ?: run {
                        diagnosticCodes.add("invalid_patch_entry")
                        return
                    }
                    val patchErr = applySinglePatchOp(patchObj, draftNodes, draftData, draftComputed)
                    if (patchErr != null) {
                        diagnosticCodes.add(patchErr)
                        return // Atomic rollback: discard entire batch, keep last valid snapshot
                    }
                }

                val candidate = buildWorkingSnapshot(draftNodes, draftData, draftComputed, null)
                val validation = GenUiValidator.validateAndAutoFix(
                    snapshot = candidate,
                    isSealed = false,
                    byteCount = totalBytes,
                    maxLiveChars = maxLiveChars,
                )
                if (!validation.valid || validation.snapshot == null) {
                    diagnosticCodes.addAll(validation.diagnostics.codes)
                    return // Atomic rollback
                }

                // Keep unresolved references and expressions in the working set for the next patch.
                nodes = draftNodes
                data = draftData
                computed = draftComputed
                diagnosticCodes.addAll(validation.diagnostics.codes)
                publishedSnapshot = validation.snapshot
                fixCount += validation.diagnostics.fixCount
                acceptedBySeq[effectiveSeq] = canonicalBody
                nextSeq = effectiveSeq + 1
            }

            "seal" -> {
                if (lifecycle != GenUiSurfaceLifecycle.OPEN) {
                    diagnosticCodes.add("seal_before_open_rejected")
                    return
                }
                val candidate = buildWorkingSnapshot(
                    currentNodes = nodes,
                    currentData = data,
                    currentComputed = computed,
                    currentLive = if (mode == GenUiNativeContract.MODE_LIVE) live else null,
                )
                val validation = GenUiValidator.validateAndAutoFix(
                    snapshot = candidate,
                    isSealed = true,
                    byteCount = totalBytes,
                    maxLiveChars = maxLiveChars,
                )
                acceptedBySeq[effectiveSeq] = canonicalBody
                nextSeq = effectiveSeq + 1
                fixCount += validation.diagnostics.fixCount
                diagnosticCodes.addAll(validation.diagnostics.codes)
                if (validation.valid && validation.snapshot != null) {
                    nodes = LinkedHashMap(validation.snapshot.nodes)
                    data = LinkedHashMap(validation.snapshot.data)
                    computed = LinkedHashMap(validation.snapshot.computed)
                    live = validation.snapshot.live?.let { LinkedHashMap(it) } ?: LinkedHashMap()
                    publishedSnapshot = validation.snapshot
                    lifecycle = GenUiSurfaceLifecycle.SEALED
                } else {
                    publishedSnapshot = null
                    lifecycle = GenUiSurfaceLifecycle.FALLBACK
                }
            }

            else -> {
                diagnosticCodes.add("unknown_op")
            }
        }
    }

    private fun requireRebuild(code: String) {
        lifecycle = GenUiSurfaceLifecycle.REBUILD_REQUIRED
        diagnosticCodes.add(code)
    }

    private fun applySinglePatchOp(
        patchObj: JsonObject,
        draftNodes: MutableMap<String, JsonObject>,
        draftData: MutableMap<String, JsonElement>,
        draftComputed: MutableMap<String, JsonElement>,
    ): String? {
        val op = (patchObj["op"] as? JsonPrimitive)?.contentOrNull
        if (op != "add" && op != "replace" && op != "remove") {
            return "invalid_patch_op"
        }
        val path = (patchObj["path"] as? JsonPrimitive)?.contentOrNull
            ?: return "missing_patch_path"
        val segments = path.split("/")
        // Strictly allow ONLY `/nodes/{id}`, `/data/{key}`, `/computed/{key}` (no array index, no deep paths)
        if (segments.size != 3 || segments[0].isNotEmpty()) {
            return "invalid_patch_path_depth"
        }
        val bucket = segments[1]
        val key = segments[2]
        if (!GenUiNativeContract.isValidIdentifier(key)) {
            return "invalid_patch_key"
        }
        val value = patchObj["value"]
        if (op != "remove" && value == null) {
            return "missing_patch_value"
        }

        return when (bucket) {
            "nodes" -> {
                when (op) {
                    "add" -> {
                        if (key in draftNodes) return "duplicate_node_id"
                        val nodeObj = value as? JsonObject ?: return "node_value_must_be_object"
                        if (draftNodes.size >= GenUiNativeContract.MAX_NODES) return "max_nodes_exceeded"
                        draftNodes[key] = nodeObj
                        null
                    }
                    "replace" -> {
                        val existing = draftNodes[key] ?: return "replace_missing_node"
                        val nodeObj = value as? JsonObject ?: return "node_value_must_be_object"
                        val oldType = (existing["type"] as? JsonPrimitive)?.contentOrNull
                        val newType = (nodeObj["type"] as? JsonPrimitive)?.contentOrNull
                        if (oldType != newType) return "node_type_swap_forbidden"
                        draftNodes[key] = nodeObj
                        null
                    }
                    "remove" -> {
                        if (key !in draftNodes) return "remove_missing_node"
                        if (key == GenUiNativeContract.ROOT_NODE_ID) return "cannot_remove_root"
                        draftNodes.remove(key)
                        null
                    }
                    else -> "invalid_patch_op"
                }
            }
            "data" -> {
                when (op) {
                    "add" -> {
                        draftData[key] = value!!
                        null
                    }
                    "replace" -> {
                        if (key !in draftData) return "replace_missing_data"
                        draftData[key] = value!!
                        null
                    }
                    "remove" -> {
                        if (key !in draftData) return "remove_missing_data"
                        draftData.remove(key)
                        null
                    }
                    else -> "invalid_patch_op"
                }
            }
            "computed" -> {
                when (op) {
                    "add" -> {
                        draftComputed[key] = value!!
                        null
                    }
                    "replace" -> {
                        if (key !in draftComputed) return "replace_missing_computed"
                        draftComputed[key] = value!!
                        null
                    }
                    "remove" -> {
                        if (key !in draftComputed) return "remove_missing_computed"
                        draftComputed.remove(key)
                        null
                    }
                    else -> "invalid_patch_op"
                }
            }
            else -> "invalid_patch_bucket"
        }
    }

    private fun applyLivePatchOp(
        patchObj: JsonObject,
        draftLive: MutableMap<String, JsonElement>,
    ): String? {
        val op = (patchObj["op"] as? JsonPrimitive)?.contentOrNull
        if (op != "add") {
            return "live_patch_only_allows_add"
        }
        val path = (patchObj["path"] as? JsonPrimitive)?.contentOrNull
            ?: return "missing_patch_path"
        val value = patchObj["value"] ?: return "missing_patch_value"
        return when (path) {
            "/live/html" -> {
                if ("html" in draftLive) return "duplicate_live_html"
                val html = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return "live_html_must_be_string"
                if (html.isBlank()) return "missing_live_html"
                draftLive["html"] = JsonPrimitive(html)
                null
            }
            "/live/runtime" -> {
                if ("runtime" in draftLive) return "duplicate_live_runtime"
                val arr = value as? JsonArray ?: return "live_runtime_must_be_array"
                for (el in arr) {
                    val rt = (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase()
                        ?: return "invalid_live_runtime_item"
                    if (rt !in GenUiNativeContract.ALLOWED_LIVE_RUNTIMES) {
                        return "unsupported_live_runtime"
                    }
                }
                draftLive["runtime"] = arr
                null
            }
            else -> "invalid_live_patch_path"
        }
    }

    private fun buildWorkingSnapshot(
        currentNodes: Map<String, JsonObject>,
        currentData: Map<String, JsonElement>,
        currentComputed: Map<String, JsonElement>,
        currentLive: Map<String, JsonElement>? = null,
    ): GenUiSurfaceSnapshot = GenUiSurfaceSnapshot(
        v = GenUiNativeContract.PROTOCOL_VERSION,
        surfaceId = surfaceId,
        mode = mode,
        revision = revision,
        sourceMessageId = sourceMessageId,
        sourceToolCallId = sourceToolCallId,
        fallback = fallback,
        initialHeight = initialHeight,
        aspectRatio = aspectRatio,
        root = GenUiNativeContract.ROOT_NODE_ID,
        nodes = LinkedHashMap(currentNodes),
        data = LinkedHashMap(currentData),
        computed = LinkedHashMap(currentComputed),
        live = currentLive?.let { JsonObject(LinkedHashMap(it)) },
    )

    companion object {
        /**
         * Normalize `render_native_ui` tool call arguments `{fallback, initialHeight?, aspectRatio?, nodes:[{id,type,...}], data, computed?}`
         * into the exact same validated `GenUiSurfaceSnapshot` as the JSONL fence path (§2.1).
         */
        fun fromRenderNativeToolInput(
            toolInputJson: String,
            surfaceId: String,
            sourceMessageId: String = "",
            sourceToolCallId: String? = null,
            revision: Int = 1,
            isSealed: Boolean = true,
        ): GenUiValidationOutcome {
            val raw = toolInputJson.trim()
            val byteCount = raw.encodeToByteArray().size
            if (byteCount > GenUiNativeContract.MAX_NATIVE_BYTES) {
                return GenUiValidationOutcome(
                    snapshot = null,
                    fallbackText = "界面数据超出限制。",
                    valid = false,
                    degradedToFallback = true,
                    diagnostics = GenUiValidationDiagnostics(listOf("total_bytes_exceeded"), byteCount, 0, 0),
                )
            }
            val scanErr = GenUiJsonSafetyScanner.check(raw)
            if (scanErr != null) {
                return GenUiValidationOutcome(
                    snapshot = null,
                    fallbackText = "界面数据格式无效。",
                    valid = false,
                    degradedToFallback = true,
                    diagnostics = GenUiValidationDiagnostics(listOf(scanErr), byteCount, 0, 0),
                )
            }
            val obj = runCatching { GenUiNativeContract.json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                ?: return GenUiValidationOutcome(
                    snapshot = null,
                    fallbackText = "界面数据格式无效。",
                    valid = false,
                    degradedToFallback = true,
                    diagnostics = GenUiValidationDiagnostics(listOf("invalid_tool_json"), byteCount, 0, 0),
                )
            val fallback = (obj["fallback"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            val safeFallback = fallback.ifEmpty { "界面暂不可用。" }
            val nodesArray = obj["nodes"] as? JsonArray
            val dataObj = (obj["data"] as? JsonObject) ?: if (!isSealed) JsonObject(emptyMap()) else null
            val computedObj = obj["computed"] as? JsonObject
            val initialHeight = (obj["initialHeight"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            val aspectRatio = (obj["aspectRatio"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
            if ((isSealed && fallback.isEmpty()) || nodesArray == null || dataObj == null ||
                obj.keys.any { it !in GenUiCatalog.renderNativeUiInputSchema().properties } ||
                ("computed" in obj && computedObj == null)
            ) {
                return GenUiValidationOutcome(
                    snapshot = null,
                    fallbackText = safeFallback,
                    valid = false,
                    degradedToFallback = true,
                    diagnostics = GenUiValidationDiagnostics(listOf("invalid_tool_fields"), byteCount, 0, 0),
                )
            }
            val nodesMap = LinkedHashMap<String, JsonObject>(nodesArray.size)
            for (el in nodesArray) {
                val nodeObj = el as? JsonObject ?: return GenUiValidationOutcome(
                    snapshot = null,
                    fallbackText = safeFallback,
                    valid = false,
                    degradedToFallback = true,
                    diagnostics = GenUiValidationDiagnostics(listOf("invalid_node_entry"), byteCount, 0, 0),
                )
                val nodeId = (nodeObj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (nodeId == null || !GenUiNativeContract.isValidIdentifier(nodeId) || nodeId in nodesMap) {
                    return GenUiValidationOutcome(
                        snapshot = null,
                        fallbackText = safeFallback,
                        valid = false,
                        degradedToFallback = true,
                        diagnostics = GenUiValidationDiagnostics(listOf("duplicate_or_invalid_node_id"), byteCount, 0, 0),
                    )
                }
                nodesMap[nodeId] = JsonObject(nodeObj.filterKeys { it != "id" })
            }
            val snapshot = GenUiSurfaceSnapshot(
                v = GenUiNativeContract.PROTOCOL_VERSION,
                surfaceId = surfaceId,
                mode = GenUiNativeContract.MODE_NATIVE,
                revision = revision,
                sourceMessageId = sourceMessageId,
                sourceToolCallId = sourceToolCallId,
                fallback = safeFallback,
                initialHeight = initialHeight,
                aspectRatio = aspectRatio,
                root = GenUiNativeContract.ROOT_NODE_ID,
                nodes = nodesMap,
                data = LinkedHashMap(dataObj),
                computed = computedObj?.let { LinkedHashMap(it) } ?: emptyMap(),
            )
            return GenUiValidator.validateAndAutoFix(snapshot, isSealed, byteCount).withHintDiagnostics(obj, snapshot)
        }

        /**
         * Normalize `render_live_widget` tool call arguments `{fallback, initialHeight?, aspectRatio?, html, runtime?}`
         * into a validated `GenUiSurfaceSnapshot(mode="live", live={html, runtime})` (§2.1, §2.2, §2.4).
         */
        fun fromRenderLiveToolInput(
            toolInputJson: String,
            surfaceId: String,
            sourceMessageId: String = "",
            sourceToolCallId: String? = null,
            revision: Int = 1,
            maxLiveChars: Int = GenUiNativeContract.DEFAULT_MAX_LIVE_CHARS,
        ): GenUiValidationOutcome {
            val raw = toolInputJson.trim()
            val byteCount = raw.encodeToByteArray().size
            if (byteCount > GenUiNativeContract.MAX_LIVE_BYTES) {
                return GenUiValidationOutcome(
                    snapshot = null,
                    fallbackText = "实时交互页面超出 64 KiB 限制。",
                    valid = false,
                    degradedToFallback = true,
                    diagnostics = GenUiValidationDiagnostics(listOf("live_total_bytes_exceeded"), byteCount, 0, 0),
                )
            }
            val scanErr = GenUiJsonSafetyScanner.check(raw)
            if (scanErr != null) {
                return GenUiValidationOutcome(
                    snapshot = null,
                    fallbackText = "实时交互页面格式无效。",
                    valid = false,
                    degradedToFallback = true,
                    diagnostics = GenUiValidationDiagnostics(listOf(scanErr), byteCount, 0, 0),
                )
            }
            val obj = runCatching { GenUiNativeContract.json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                ?: return GenUiValidationOutcome(
                    snapshot = null,
                    fallbackText = "实时交互页面格式无效。",
                    valid = false,
                    degradedToFallback = true,
                    diagnostics = GenUiValidationDiagnostics(listOf("invalid_tool_json"), byteCount, 0, 0),
                )
            val fallback = (obj["fallback"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            val safeFallback = fallback.ifEmpty { "实时交互页面暂不可用。" }
            val html = (obj["html"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            val runtimeArr = obj["runtime"] as? JsonArray
            val initialHeight = (obj["initialHeight"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            val aspectRatio = (obj["aspectRatio"] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
            if (fallback.isEmpty() || html.isNullOrEmpty() ||
                obj.keys.any { it !in GenUiCatalog.renderLiveWidgetInputSchema().properties } ||
                ("runtime" in obj && runtimeArr == null)
            ) {
                return GenUiValidationOutcome(
                    snapshot = null,
                    fallbackText = safeFallback,
                    valid = false,
                    degradedToFallback = true,
                    diagnostics = GenUiValidationDiagnostics(listOf("invalid_live_tool_fields"), byteCount, 0, 0),
                )
            }
            val liveObj = buildJsonObject {
                put("html", html)
                if (runtimeArr != null) {
                    put("runtime", runtimeArr)
                }
            }
            val snapshot = GenUiSurfaceSnapshot(
                v = GenUiNativeContract.PROTOCOL_VERSION,
                surfaceId = surfaceId,
                mode = GenUiNativeContract.MODE_LIVE,
                revision = revision,
                sourceMessageId = sourceMessageId,
                sourceToolCallId = sourceToolCallId,
                fallback = fallback,
                initialHeight = initialHeight,
                aspectRatio = aspectRatio,
                root = GenUiNativeContract.ROOT_NODE_ID,
                nodes = emptyMap(),
                data = emptyMap(),
                computed = emptyMap(),
                live = liveObj,
            )
            return GenUiValidator.validateAndAutoFix(
                snapshot = snapshot,
                isSealed = true,
                byteCount = byteCount,
                maxLiveChars = maxLiveChars,
            ).withHintDiagnostics(obj, snapshot)
        }

        private fun GenUiValidationOutcome.withHintDiagnostics(obj: JsonObject, snapshot: GenUiSurfaceSnapshot): GenUiValidationOutcome {
            val extra = buildList {
                if ("initialHeight" in obj && snapshot.initialHeight == null) add("defaulted_initialHeight")
                if ("aspectRatio" in obj && snapshot.aspectRatio == null) add("defaulted_aspectRatio")
            }
            return copy(diagnostics = diagnostics.copy(codes = diagnostics.codes + extra, fixCount = diagnostics.fixCount + extra.size))
        }
    }
}

@Serializable
data class GenUiSplitTextSegment(
    val text: String,
    val surfaceJson: String? = null,
)

/**
 * Swift-friendly JSON bridge over the KMP Native v2 protocol, formula engine, and validator.
 */
object GenUiNativeBridge {
    fun supportedPrimitives(): List<String> = GenUiCatalog.supportedRenderKeys()

    fun renderNativeUiToolSchemaJson(): String = GenUiCatalog.renderNativeUiToolSchemaJson()

    fun renderLiveWidgetToolSchemaJson(): String = GenUiCatalog.renderLiveWidgetToolSchemaJson()

    fun parseAndValidateFence(
        fenceBody: String,
        surfaceId: String,
        sourceMessageId: String = "",
        revision: Int = 1,
        isStreaming: Boolean = false,
        succeeded: Boolean = true,
        maxLiveChars: Int = GenUiNativeContract.DEFAULT_MAX_LIVE_CHARS,
        allowLiveMode: Boolean = true,
    ): String {
        val reducer = GenUiStreamReducer(
            surfaceId = surfaceId,
            sourceMessageId = sourceMessageId,
            revision = revision,
            maxLiveChars = maxLiveChars,
            allowLiveMode = allowLiveMode,
        )
        reducer.feedCumulativeText(fenceBody)
        val state = if (isStreaming) reducer.currentState() else reducer.finish(succeeded)
        return state.toJsonString()
    }

    fun normalizeRenderNativeTool(
        toolInputJson: String,
        surfaceId: String,
        sourceMessageId: String = "",
        sourceToolCallId: String? = null,
        revision: Int = 1,
    ): String = GenUiStreamReducer.fromRenderNativeToolInput(
        toolInputJson = toolInputJson,
        surfaceId = surfaceId,
        sourceMessageId = sourceMessageId,
        sourceToolCallId = sourceToolCallId,
        revision = revision,
    ).toJsonString()

    fun normalizeRenderLiveTool(
        toolInputJson: String,
        surfaceId: String,
        sourceMessageId: String = "",
        sourceToolCallId: String? = null,
        revision: Int = 1,
        maxLiveChars: Int = GenUiNativeContract.DEFAULT_MAX_LIVE_CHARS,
    ): String = GenUiStreamReducer.fromRenderLiveToolInput(
        toolInputJson = toolInputJson,
        surfaceId = surfaceId,
        sourceMessageId = sourceMessageId,
        sourceToolCallId = sourceToolCallId,
        revision = revision,
        maxLiveChars = maxLiveChars,
    ).toJsonString()

    fun validatePersistedSurface(
        surfaceJson: String,
        maxLiveChars: Int = GenUiNativeContract.DEFAULT_MAX_LIVE_CHARS,
    ): String {
        val byteCount = surfaceJson.encodeToByteArray().size
        if (byteCount > GenUiNativeContract.MAX_NATIVE_BYTES) {
            return GenUiValidationOutcome(
                snapshot = null,
                fallbackText = "界面数据超出限制。",
                valid = false,
                degradedToFallback = true,
                diagnostics = GenUiValidationDiagnostics(listOf("total_bytes_exceeded"), byteCount, 0, 0),
            ).toJsonString()
        }
        val scanErr = GenUiJsonSafetyScanner.check(surfaceJson)
        if (scanErr != null) {
            return GenUiValidationOutcome(
                snapshot = null,
                fallbackText = "界面数据格式无效。",
                valid = false,
                degradedToFallback = true,
                diagnostics = GenUiValidationDiagnostics(listOf(scanErr), byteCount, 0, 0),
            ).toJsonString()
        }
        val parsed = GenUiSurfaceSnapshot.fromJsonString(surfaceJson)
            ?: return GenUiValidationOutcome(
                snapshot = null,
                fallbackText = "界面数据格式无效。",
                valid = false,
                degradedToFallback = true,
                diagnostics = GenUiValidationDiagnostics(listOf("invalid_surface_json"), byteCount, 0, 0),
            ).toJsonString()
        return GenUiValidator.validateAndAutoFix(
            snapshot = parsed,
            isSealed = true,
            byteCount = byteCount,
            maxLiveChars = maxLiveChars,
        ).toJsonString()
    }

    fun evaluateFormulas(
        dataJson: String,
        computedJson: String,
        previousValuesJson: String? = null,
        previousErrorsJson: String? = null,
        changedDataKeys: List<String>? = null,
    ): String {
        val dataObj = runCatching { GenUiNativeContract.json.parseToJsonElement(dataJson) as? JsonObject }.getOrNull().orEmpty()
        val computedObj = runCatching { GenUiNativeContract.json.parseToJsonElement(computedJson) as? JsonObject }.getOrNull().orEmpty()
        val prevValues = previousValuesJson?.let {
            runCatching { GenUiNativeContract.json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }.orEmpty()
        val prevErrors = previousErrorsJson?.let {
            runCatching { GenUiNativeContract.json.decodeFromString<Map<String, String>>(it) }.getOrNull()
        }.orEmpty()
        return GenUiFormulaEngine.evaluate(
            data = dataObj,
            computed = computedObj,
            previousValues = prevValues,
            previousErrors = prevErrors,
            changedDataKeys = changedDataKeys?.toSet(),
        ).toJsonString()
    }

    /**
     * Split an assistant Markdown text containing top-level `genui` fences into ordered
     * persistence segments: beforeText, Text(fallback, surfaceJson), afterText (§2.4).
     * Never keeps the raw fence once validated; failed/unsealed fences degrade cleanly to fallback text.
     */
    fun splitTopLevelGenUiFences(
        markdown: String,
        surfaceIdPrefix: String,
        sourceMessageId: String,
        succeeded: Boolean = true,
        maxLiveChars: Int = GenUiNativeContract.DEFAULT_MAX_LIVE_CHARS,
        allowLiveMode: Boolean = true,
    ): List<GenUiSplitTextSegment> {
        if (!markdown.contains("genui")) {
            return listOf(GenUiSplitTextSegment(text = markdown, surfaceJson = null))
        }
        val normalized = markdown.replace("\r\n", "\n").replace("\r", "\n")
        val lines = normalized.split('\n')
        val out = mutableListOf<GenUiSplitTextSegment>()
        val proseBuffer = StringBuilder()
        var fenceIndex = 0
        var openMarker: Char? = null
        var openLength = 0
        var isGenUiOpen = false
        val fenceBody = StringBuilder()
        val blockContext = GenUiFenceClassifier.BlockContext()

        fun flushProse() {
            val text = proseBuffer.toString().trim('\n')
            if (text.isNotEmpty()) {
                out.add(GenUiSplitTextSegment(text = text, surfaceJson = null))
            }
            proseBuffer.clear()
        }

        for ((idx, line) in lines.withIndex()) {
            val isLast = idx == lines.lastIndex
            if (openMarker != null) {
                if (GenUiFenceClassifier.isClosingFence(line, openMarker, openLength)) {
                    val wasGenUi = isGenUiOpen
                    openMarker = null
                    openLength = 0
                    isGenUiOpen = false
                    if (wasGenUi) {
                        fenceIndex++
                        val reducer = GenUiStreamReducer(
                            surfaceId = "${surfaceIdPrefix}_$fenceIndex",
                            sourceMessageId = sourceMessageId,
                            revision = 1,
                            maxLiveChars = maxLiveChars,
                            allowLiveMode = allowLiveMode,
                        )
                        reducer.feedCumulativeText(fenceBody.toString())
                        val state = reducer.finish(succeeded)
                        val snap = state.snapshot
                        if (succeeded && state.isSealed && snap != null) {
                            out.add(GenUiSplitTextSegment(text = snap.fallback, surfaceJson = snap.toJsonString()))
                        } else {
                            out.add(GenUiSplitTextSegment(text = state.fallbackText, surfaceJson = null))
                        }
                        fenceBody.clear()
                    } else {
                        proseBuffer.append(line)
                        if (!isLast) proseBuffer.append('\n')
                    }
                } else {
                    if (isGenUiOpen) {
                        fenceBody.append(line).append('\n')
                    } else {
                        proseBuffer.append(line)
                        if (!isLast) proseBuffer.append('\n')
                    }
                }
            } else {
                val isTopLevel = blockContext.isTopLevel(line)
                val parsed = if (isTopLevel) GenUiFenceClassifier.parseOpeningFence(line) else null
                if (parsed != null) {
                    openMarker = parsed.marker
                    openLength = parsed.runLength
                    if (parsed.genUiTag == GenUiSegmentedFenceTag.GENUI) {
                        flushProse()
                        isGenUiOpen = true
                        fenceBody.clear()
                    } else {
                        isGenUiOpen = false
                        proseBuffer.append(line)
                        if (!isLast) proseBuffer.append('\n')
                    }
                } else {
                    proseBuffer.append(line)
                    if (!isLast) proseBuffer.append('\n')
                }
            }
        }

        if (isGenUiOpen) {
            // Unclosed genui fence at end of message: degrade to fallback text without interactive controls
            fenceIndex++
            val reducer = GenUiStreamReducer(
                surfaceId = "${surfaceIdPrefix}_$fenceIndex",
                sourceMessageId = sourceMessageId,
                revision = 1,
                maxLiveChars = maxLiveChars,
                allowLiveMode = allowLiveMode,
            )
            reducer.feedCumulativeText(fenceBody.toString())
            val state = reducer.finish(succeeded = false)
            out.add(GenUiSplitTextSegment(text = state.fallbackText, surfaceJson = null))
        }
        flushProse()
        return if (out.isEmpty()) listOf(GenUiSplitTextSegment(text = markdown, surfaceJson = null)) else out
    }

    private fun parseOpeningFenceLine(line: String): Triple<Char, Int, String>? {
        var idx = 0
        while (idx < line.length && idx < 3 && line[idx] == ' ') idx++
        if (idx >= line.length) return null
        val marker = line[idx]
        if (marker != '`' && marker != '~') return null
        var run = 0
        while (idx + run < line.length && line[idx + run] == marker) run++
        if (run < 3) return null
        val info = line.substring(idx + run)
        if (marker == '`' && info.contains('`')) return null
        return Triple(marker, run, info.trim())
    }

    private fun isClosingFenceLine(line: String, marker: Char, minLength: Int): Boolean {
        var idx = 0
        while (idx < line.length && idx < 3 && line[idx] == ' ') idx++
        if (idx >= line.length || line[idx] != marker) return false
        var run = 0
        while (idx + run < line.length && line[idx + run] == marker) run++
        if (run < minLength) return false
        return line.substring(idx + run).trim().isEmpty()
    }
}
