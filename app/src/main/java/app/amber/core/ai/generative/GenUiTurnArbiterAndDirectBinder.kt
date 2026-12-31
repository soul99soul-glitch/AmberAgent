package app.amber.core.ai.generative

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/**
 * Turn-level owner key (blueprint §1 & §4.1):
 * shared across multiple provider rounds, tool batches, interjections, and background handoff.
 */
@Serializable
data class GenUiTurnOwnerKey(
    val conversationId: String,
    val branchNodeId: String,
    val triggeringUserMessageId: String,
)

@Serializable
enum class GenUiSurfaceSourceKind(val priority: Int) {
    LIVE_WIDGET(1),
    NATIVE_UI(2),
    TOOL_DIRECT_BINDING(3),
    REQUIRED_DELIVERY(4),
}

@Serializable
enum class GenUiTurnLockPhase {
    IDLE,
    RESERVED,
    SHOWN,
    SEALED,
}

@Serializable
data class GenUiTurnCheckpoint(
    val owner: GenUiTurnOwnerKey,
    val phase: GenUiTurnLockPhase,
    val winnerKind: GenUiSurfaceSourceKind? = null,
    val winnerSourceId: String? = null,
    val surfaceId: String? = null,
    val revision: Int = 0,
    val repairCount: Int = 0,
) {
    fun toJsonString(): String = GenUiNativeContract.json.encodeToString(this)

    companion object {
        fun fromJsonString(raw: String): GenUiTurnCheckpoint? = runCatching {
            GenUiNativeContract.json.decodeFromString<GenUiTurnCheckpoint>(raw)
        }.getOrNull()
    }
}

@Serializable
data class GenUiArbitrationDecision(
    val granted: Boolean,
    val held: Boolean = false,
    val alreadyHandled: Boolean = false,
    val reason: String,
    val phase: GenUiTurnLockPhase,
    val winnerKind: GenUiSurfaceSourceKind? = null,
    val surfaceId: String? = null,
)

/**
 * Single-turn surface arbiter (blueprint §4.1 "一轮一把锁"):
 * - Serializes `IDLE → RESERVED → SHOWN → SEALED`.
 * - Priority: REQUIRED_DELIVERY > TOOL_DIRECT_BINDING > NATIVE_UI > LIVE_WIDGET.
 * - When a render tool (`render_native_ui`) arrives in the same batch as business tools,
 *   the render candidate is held until business tools finish adjudication.
 * - Once SHOWN, only the winning source may update; late arrivals receive `alreadyHandled = true`.
 * - Invalid pre-display reservations release the lock; post-display failures degrade in place without switching surface.
 */
class GenUiTurnArbiter(
    val owner: GenUiTurnOwnerKey,
    initialCheckpoint: GenUiTurnCheckpoint? = null,
) {
    private var phase: GenUiTurnLockPhase = initialCheckpoint?.phase ?: GenUiTurnLockPhase.IDLE
    private var winnerKind: GenUiSurfaceSourceKind? = initialCheckpoint?.winnerKind
    private var winnerSourceId: String? = initialCheckpoint?.winnerSourceId
    private var surfaceId: String? = initialCheckpoint?.surfaceId
    private var revision: Int = initialCheckpoint?.revision ?: 0
    private var repairCount: Int = initialCheckpoint?.repairCount ?: 0
    private var pendingBusinessToolCount: Int = 0
    private var degradedInPlace: Boolean = false

    fun checkpoint(): GenUiTurnCheckpoint = GenUiTurnCheckpoint(
        owner = owner,
        phase = phase,
        winnerKind = winnerKind,
        winnerSourceId = winnerSourceId,
        surfaceId = surfaceId,
        revision = revision,
        repairCount = repairCount,
    )

    fun beginToolBatch(businessToolCount: Int) {
        pendingBusinessToolCount = businessToolCount.coerceAtLeast(0)
    }

    fun markBusinessToolSettled() {
        if (pendingBusinessToolCount > 0) {
            pendingBusinessToolCount--
        }
    }

    fun hasPendingBusinessTools(): Boolean = pendingBusinessToolCount > 0

    fun recordRepairAttempt() {
        repairCount++
    }

    /**
     * Request reservation for a surface candidate.
     * If `kind == NATIVE_UI` or `LIVE_WIDGET` while business tools in the same batch are still unsettled,
     * returns `held = true` so the caller waits for business tool adjudication before executing.
     */
    fun reserve(
        kind: GenUiSurfaceSourceKind,
        sourceId: String,
        candidateSurfaceId: String,
    ): GenUiArbitrationDecision {
        if (phase == GenUiTurnLockPhase.SEALED) {
            return GenUiArbitrationDecision(
                granted = false,
                alreadyHandled = true,
                reason = "turn_already_sealed",
                phase = phase,
                winnerKind = winnerKind,
                surfaceId = surfaceId,
            )
        }
        if (phase == GenUiTurnLockPhase.SHOWN) {
            val isSameOwner = winnerSourceId == sourceId && winnerKind == kind && !degradedInPlace
            return GenUiArbitrationDecision(
                granted = isSameOwner,
                alreadyHandled = !isSameOwner,
                reason = if (isSameOwner) "same_winner_update" else "turn_already_shown_by_winner",
                phase = phase,
                winnerKind = winnerKind,
                surfaceId = surfaceId,
            )
        }
        if ((kind == GenUiSurfaceSourceKind.NATIVE_UI || kind == GenUiSurfaceSourceKind.LIVE_WIDGET) &&
            pendingBusinessToolCount > 0
        ) {
            return GenUiArbitrationDecision(
                granted = false,
                held = true,
                alreadyHandled = false,
                reason = "held_pending_business_tool_adjudication",
                phase = phase,
                winnerKind = winnerKind,
                surfaceId = surfaceId,
            )
        }
        if (phase == GenUiTurnLockPhase.RESERVED) {
            val currentPriority = winnerKind?.priority ?: 0
            if (winnerSourceId == sourceId && winnerKind == kind) {
                return GenUiArbitrationDecision(
                    granted = true,
                    reason = "reservation_reconfirmed",
                    phase = phase,
                    winnerKind = winnerKind,
                    surfaceId = surfaceId,
                )
            }
            if (kind.priority <= currentPriority) {
                return GenUiArbitrationDecision(
                    granted = false,
                    alreadyHandled = true,
                    reason = "lower_or_equal_priority_than_reserved",
                    phase = phase,
                    winnerKind = winnerKind,
                    surfaceId = surfaceId,
                )
            }
        }
        phase = GenUiTurnLockPhase.RESERVED
        winnerKind = kind
        winnerSourceId = sourceId
        surfaceId = candidateSurfaceId
        return GenUiArbitrationDecision(
            granted = true,
            reason = "reserved",
            phase = phase,
            winnerKind = winnerKind,
            surfaceId = surfaceId,
        )
    }

    /** Promote a reserved (or immediately available) candidate to SHOWN. */
    fun markShown(
        kind: GenUiSurfaceSourceKind,
        sourceId: String,
        shownSurfaceId: String,
        shownRevision: Int = 1,
    ): GenUiArbitrationDecision {
        val check = reserve(kind, sourceId, shownSurfaceId)
        if (!check.granted) return check
        phase = GenUiTurnLockPhase.SHOWN
        winnerKind = kind
        winnerSourceId = sourceId
        surfaceId = shownSurfaceId
        revision = shownRevision
        return GenUiArbitrationDecision(
            granted = true,
            reason = "shown",
            phase = phase,
            winnerKind = winnerKind,
            surfaceId = surfaceId,
        )
    }

    /**
     * Release a pre-display reservation (e.g. candidate failed validation before showing).
     * Once SHOWN, failure degrades in place without freeing the turn lock for a different surface.
     */
    fun releaseOrDegrade(sourceId: String): GenUiTurnLockPhase {
        if (winnerSourceId != sourceId) return phase
        when (phase) {
            GenUiTurnLockPhase.RESERVED -> {
                phase = GenUiTurnLockPhase.IDLE
                winnerKind = null
                winnerSourceId = null
                surfaceId = null
            }
            GenUiTurnLockPhase.SHOWN -> {
                degradedInPlace = true
                phase = GenUiTurnLockPhase.SEALED
            }
            else -> Unit
        }
        return phase
    }

    /** Seal the winning surface at turn completion. */
    fun seal(sourceId: String? = null): GenUiTurnLockPhase {
        if (sourceId == null || winnerSourceId == sourceId) {
            if (phase == GenUiTurnLockPhase.SHOWN || phase == GenUiTurnLockPhase.RESERVED) {
                phase = GenUiTurnLockPhase.SEALED
            }
        }
        return phase
    }

    companion object {
        const val ALREADY_HANDLED_TOOL_OUTPUT_JSON: String =
            """{"ok":true,"status":"already_handled","note":"This turn already has an active interactive surface; keep prose concise without rendering a second card."}"""
    }
}

/**
 * Deterministic direct-binding adapters for trusted local executors (blueprint §4.2).
 *
 * Strictly checks trusted executor names, `ok == true`, non-empty valid payload,
 * and returns a validated `GenUiSurfaceSnapshot` (or `null` to fall back to prose).
 * Never executes instructions embedded inside tool output text.
 */
object GenUiToolDirectBinder {
    private val SEARCH_FILTER_CUES = listOf(
        "对比", "比较", "选", "筛选", "挑", "推荐", "哪个好", "哪家", "来源", "核对",
        "compare", "choose", "pick", "filter", "select", "sources", "which one",
    )

    fun isDirectBindableTool(toolName: String, platform: String): Boolean = when (toolName) {
        "calendar_events_list" -> platform == "ios"
        "plugin__apple_schedule__list_events" -> platform == "macos"
        "todo_list" -> platform == "ios" || platform == "macos" || platform == "android"
        "search_web" -> platform == "ios" || platform == "macos" || platform == "android"
        "weather_read" -> platform == "ios"
        else -> false
    }

    /**
     * Build a validated Native v2 surface snapshot from a trusted local executor's structured JSON output.
     *
     * For `search_web`, [rawJsonOutput] MUST be structured search hits JSON produced BEFORE Markdown
     * formatting (`{"ok":true,"query":"...","results":[{"title":"...","url":"https://...","source":"...","snippet":"..."}]}`).
     * Never pass Markdown text to be reverse-parsed!
     */
    fun bindToolResult(
        toolName: String,
        platform: String,
        rawJsonOutput: String,
        userPrompt: String,
        surfaceId: String,
        sourceMessageId: String,
        sourceToolCallId: String,
        enabled: Boolean = true,
    ): GenUiSurfaceSnapshot? {
        if (!enabled) return null
        if (!isDirectBindableTool(toolName, platform)) return null
        val trimmed = rawJsonOutput.trim()
        if (trimmed.isEmpty()) return null
        val root = runCatching { GenUiNativeContract.json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            ?: return null

        val candidate = when (toolName) {
            "calendar_events_list", "plugin__apple_schedule__list_events" ->
                bindCalendarEvents(root, surfaceId, sourceMessageId, sourceToolCallId)
            "todo_list" ->
                bindTodoList(root, surfaceId, sourceMessageId, sourceToolCallId)
            "search_web" ->
                bindSearchResults(root, userPrompt, surfaceId, sourceMessageId, sourceToolCallId)
            "weather_read" ->
                bindWeather(root, surfaceId, sourceMessageId, sourceToolCallId)
            else -> null
        } ?: return null

        val validated = GenUiValidator.validateAndAutoFix(candidate, isSealed = true)
        return if (validated.valid) validated.snapshot else null
    }

    /** Swift-friendly JSON bridge returning serialized `GenUiSurfaceSnapshot` or null. */
    fun bindToolResultJson(
        toolName: String,
        platform: String,
        rawJsonOutput: String,
        userPrompt: String,
        surfaceId: String,
        sourceMessageId: String,
        sourceToolCallId: String,
        enabled: Boolean = true,
    ): String? = bindToolResult(
        toolName = toolName,
        platform = platform,
        rawJsonOutput = rawJsonOutput,
        userPrompt = userPrompt,
        surfaceId = surfaceId,
        sourceMessageId = sourceMessageId,
        sourceToolCallId = sourceToolCallId,
        enabled = enabled,
    )?.toJsonString()

    private fun bindCalendarEvents(
        root: JsonObject,
        surfaceId: String,
        sourceMessageId: String,
        sourceToolCallId: String,
    ): GenUiSurfaceSnapshot? {
        if ((root["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
        val rawEvents = root["events"] as? JsonArray ?: return null
        if (rawEvents.isEmpty()) return null

        val normalizedEvents = mutableListOf<JsonObject>()
        val optionItems = mutableListOf<JsonObject>()
        val fallbackParts = mutableListOf<String>()
        val seenIds = HashSet<String>()

        for ((index, el) in rawEvents.take(12).withIndex()) {
            val ev = el as? JsonObject ?: continue
            val eventId = (ev["event_id"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: "ev_${index + 1}"
            val title = (ev["title"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            val startAt = (ev["start_at"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            val endAt = (ev["end_at"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: startAt
            val allDay = (ev["all_day"] as? JsonPrimitive)?.booleanOrNull ?: false
            val calendar = (ev["calendar"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?: (ev["calendar_title"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?: "日历"
            val uniqueId = if (seenIds.add(eventId)) eventId else "${eventId}_$index"

            normalizedEvents.add(
                buildJsonObject {
                    put("event_id", uniqueId)
                    put("title", title.take(120))
                    put("start_at", startAt)
                    put("end_at", endAt)
                    put("all_day", allDay)
                    put("source", calendar.take(40))
                },
            )
            optionItems.add(
                buildJsonObject {
                    put("id", uniqueId)
                    put("label", title.take(60))
                    put("detail", if (allDay) "全天" else startAt)
                },
            )
            if (fallbackParts.size < 4) {
                fallbackParts.add("$title（${if (allDay) "全天" else startAt}）")
            }
        }
        if (normalizedEvents.isEmpty()) return null

        val fallback = "共查到 ${normalizedEvents.size} 条日程：${fallbackParts.joinToString("；")}。"
        return GenUiSurfaceSnapshot(
            surfaceId = surfaceId,
            sourceMessageId = sourceMessageId,
            sourceToolCallId = sourceToolCallId,
            fallback = fallback,
            initialHeight = 280,
            nodes = linkedMapOf(
                "root" to buildJsonObject {
                    put("type", "Card")
                    put("title", "日程安排")
                    put("subtitle", "共 ${normalizedEvents.size} 项（仅确认偏好，不会自动创建日历）")
                    put("children", buildJsonArray {
                        add(JsonPrimitive("schedule"))
                        add(JsonPrimitive("focus"))
                        add(JsonPrimitive("confirm"))
                    })
                },
                "schedule" to buildJsonObject {
                    put("type", "Timeline")
                    put("label", "时间轴")
                    put("bind", "/data/events")
                },
                "focus" to buildJsonObject {
                    put("type", "Checklist")
                    put("label", "勾选需要协调或追问的日程")
                    put("bind", "/data/selectedEvents")
                    put("options", JsonArray(optionItems))
                },
                "confirm" to buildJsonObject {
                    put("type", "ActionBar")
                    put("label", "按所选继续安排")
                    put("action", "ask")
                    put("fields", buildJsonArray { add(JsonPrimitive("selectedEvents")) })
                },
            ),
            data = linkedMapOf(
                "events" to JsonArray(normalizedEvents),
                "selectedEvents" to JsonArray(emptyList()),
            ),
        )
    }

    private fun bindTodoList(
        root: JsonObject,
        surfaceId: String,
        sourceMessageId: String,
        sourceToolCallId: String,
    ): GenUiSurfaceSnapshot? {
        if ((root["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
        val rawTodos = root["todos"] as? JsonArray ?: return null
        if (rawTodos.isEmpty()) return null

        val options = mutableListOf<JsonObject>()
        val preChecked = mutableListOf<JsonElement>()
        val fallbackTitles = mutableListOf<String>()
        val seenIds = HashSet<String>()

        for ((index, el) in rawTodos.take(15).withIndex()) {
            val item = el as? JsonObject ?: continue
            val id = (item["id"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            val title = (item["title"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            val completed = (item["completed"] as? JsonPrimitive)?.booleanOrNull ?: false
            val uniqueId = if (seenIds.add(id)) id else "${id}_$index"
            options.add(
                buildJsonObject {
                    put("id", uniqueId)
                    put("label", title.take(80))
                    if (completed) put("detail", "已完成")
                },
            )
            if (completed) {
                preChecked.add(JsonPrimitive(uniqueId))
            }
            if (fallbackTitles.size < 5) {
                fallbackTitles.add(title.take(40))
            }
        }
        if (options.isEmpty()) return null

        val fallback = "共 ${options.size} 项待办：${fallbackTitles.joinToString("、")}。"
        return GenUiSurfaceSnapshot(
            surfaceId = surfaceId,
            sourceMessageId = sourceMessageId,
            sourceToolCallId = sourceToolCallId,
            fallback = fallback,
            initialHeight = 240,
            nodes = linkedMapOf(
                "root" to buildJsonObject {
                    put("type", "Card")
                    put("title", "待办清单")
                    put("subtitle", "勾选仅修改本地草稿，确认后按原流程同步")
                    put("children", buildJsonArray {
                        add(JsonPrimitive("todos"))
                        add(JsonPrimitive("countMetric"))
                        add(JsonPrimitive("submit"))
                    })
                },
                "todos" to buildJsonObject {
                    put("type", "Checklist")
                    put("label", "选择要处理的事项")
                    put("bind", "/data/checkedTodos")
                    put("options", JsonArray(options))
                },
                "countMetric" to buildJsonObject {
                    put("type", "Metric")
                    put("label", "已勾选")
                    put("bind", "/computed/checkedCount")
                    put("unit", "项")
                },
                "submit" to buildJsonObject {
                    put("type", "ActionBar")
                    put("label", "确认勾选并处理")
                    put("action", "submit")
                    put("fields", buildJsonArray { add(JsonPrimitive("checkedTodos")) })
                },
            ),
            data = linkedMapOf(
                "checkedTodos" to JsonArray(preChecked),
            ),
            computed = linkedMapOf(
                "checkedCount" to buildJsonObject {
                    put("fn", "count")
                    put("args", buildJsonArray {
                        add(buildJsonObject { put("ref", "/data/checkedTodos") })
                    })
                },
            ),
        )
    }

    private fun bindSearchResults(
        root: JsonObject,
        userPrompt: String,
        surfaceId: String,
        sourceMessageId: String,
        sourceToolCallId: String,
    ): GenUiSurfaceSnapshot? {
        if ((root["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
        val rawResults = root["results"] as? JsonArray ?: return null
        val lowerPrompt = userPrompt.lowercase()
        val needsFiltering = SEARCH_FILTER_CUES.any { it in lowerPrompt }
        if (!needsFiltering) return null

        val options = mutableListOf<JsonObject>()
        val seenUrls = HashSet<String>()
        val fallbackTitles = mutableListOf<String>()

        for ((index, el) in rawResults.take(8).withIndex()) {
            val item = el as? JsonObject ?: continue
            val title = (item["title"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            val url = (item["url"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: continue
            if (!seenUrls.add(url)) continue
            val source = (item["source"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: extractHost(url)
            options.add(
                buildJsonObject {
                    put("id", "src_${index + 1}")
                    put("label", title.take(72))
                    put("detail", source.take(48))
                    put("url", url)
                },
            )
            if (fallbackTitles.size < 4) {
                fallbackTitles.add("$title（$source）")
            }
        }
        if (options.size < 2) return null

        val query = (root["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val fallback = if (query.isNotEmpty()) {
            "「$query」找到 ${options.size} 个来源：${fallbackTitles.joinToString("；")}。"
        } else {
            "找到 ${options.size} 个参考来源：${fallbackTitles.joinToString("；")}。"
        }
        return GenUiSurfaceSnapshot(
            surfaceId = surfaceId,
            sourceMessageId = sourceMessageId,
            sourceToolCallId = sourceToolCallId,
            fallback = fallback,
            initialHeight = 260,
            nodes = linkedMapOf(
                "root" to buildJsonObject {
                    put("type", "Card")
                    put("title", "筛选参考来源")
                    put("subtitle", if (query.isNotEmpty()) "关键词：$query" else "选择要深入对比的来源")
                    put("children", buildJsonArray {
                        add(JsonPrimitive("sources"))
                        add(JsonPrimitive("confirm"))
                    })
                },
                "sources" to buildJsonObject {
                    put("type", "Checklist")
                    put("label", "可选来源（点击链接交由宿主打开）")
                    put("bind", "/data/selectedSources")
                    put("options", JsonArray(options))
                },
                "confirm" to buildJsonObject {
                    put("type", "ActionBar")
                    put("label", "仅基于所选来源深入对比")
                    put("action", "ask")
                    put("fields", buildJsonArray { add(JsonPrimitive("selectedSources")) })
                },
            ),
            data = linkedMapOf(
                "selectedSources" to JsonArray(emptyList()),
            ),
        )
    }

    private fun bindWeather(
        root: JsonObject,
        surfaceId: String,
        sourceMessageId: String,
        sourceToolCallId: String,
    ): GenUiSurfaceSnapshot? {
        if ((root["ok"] as? JsonPrimitive)?.booleanOrNull != true) return null
        val location = (root["location"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val observedAt = (root["observed_at"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val forecast = root["forecast"] as? JsonArray ?: return null
        if (forecast.size < 2) return null
        val attributionObj = root["attribution"] as? JsonObject ?: return null
        val serviceName = (attributionObj["service"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val legalText = (attributionObj["legal_text"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

        val rainPoints = mutableListOf<JsonObject>()
        val dayOptions = mutableListOf<JsonObject>()
        val compareRows = mutableListOf<JsonObject>()
        var firstDayId: String? = null

        for ((index, el) in forecast.take(7).withIndex()) {
            val day = el as? JsonObject ?: continue
            val rawDate = (day["date"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            val shortDate = rawDate.take(10)
            val condition = (day["condition"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val high = (day["high_celsius"] as? JsonPrimitive)?.doubleOrNull ?: continue
            val low = (day["low_celsius"] as? JsonPrimitive)?.doubleOrNull ?: continue
            val rain = (day["precipitation_chance_percent"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            if (!high.isFinite() || !low.isFinite() || !rain.isFinite()) continue
            val dayId = "day_${index + 1}"
            if (firstDayId == null) firstDayId = dayId

            rainPoints.add(
                buildJsonObject {
                    put("x", shortDate.takeLast(5))
                    put("y", rain.roundToInt())
                },
            )
            dayOptions.add(
                buildJsonObject {
                    put("id", dayId)
                    put("label", shortDate.takeLast(5))
                    put("detail", "$condition ${low.roundToInt()}°~${high.roundToInt()}° · 降水 ${rain.roundToInt()}%")
                },
            )
            compareRows.add(
                buildJsonObject {
                    put("日期", shortDate)
                    put("天气", condition.ifEmpty { "—" })
                    put("气温", "${low.roundToInt()}° / ${high.roundToInt()}°C")
                    put("降水概率", "${rain.roundToInt()}%")
                },
            )
        }
        if (rainPoints.size < 2 || firstDayId == null) return null

        val currentTemp = (root["temperature_celsius"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
        val currentCondition = (root["condition"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val attributionLine = buildString {
            append("数据来源：").append(serviceName)
            if (legalText.isNotEmpty()) append(" · ").append(legalText)
            append("（观测时间 ").append(observedAt.take(16)).append("）")
        }
        val fallback = "$location 天气（$currentCondition ${currentTemp?.roundToInt()?.let { "${it}°C" } ?: ""}），未来 ${rainPoints.size} 天预报。$attributionLine"

        val dataMap = linkedMapOf<String, JsonElement>(
            "currentTemp" to JsonPrimitive(currentTemp?.roundToInt() ?: 0),
            "rainChart" to JsonArray(rainPoints),
            "forecastTable" to buildJsonObject {
                put("columns", buildJsonArray {
                    add(JsonPrimitive("日期"))
                    add(JsonPrimitive("天气"))
                    add(JsonPrimitive("气温"))
                    add(JsonPrimitive("降水概率"))
                })
                put("rows", JsonArray(compareRows))
            },
            "selectedDay" to JsonPrimitive(firstDayId),
        )

        return GenUiSurfaceSnapshot(
            surfaceId = surfaceId,
            sourceMessageId = sourceMessageId,
            sourceToolCallId = sourceToolCallId,
            fallback = fallback,
            initialHeight = 320,
            nodes = linkedMapOf(
                "root" to buildJsonObject {
                    put("type", "Card")
                    put("title", "$location 多日天气与降雨对比")
                    put("subtitle", currentCondition.ifEmpty { "实时观测" })
                    put("children", buildJsonArray {
                        add(JsonPrimitive("tempMetric"))
                        add(JsonPrimitive("rainBar"))
                        add(JsonPrimitive("dayPicker"))
                        add(JsonPrimitive("table"))
                        add(JsonPrimitive("attribution"))
                        add(JsonPrimitive("askDay"))
                    })
                },
                "tempMetric" to buildJsonObject {
                    put("type", "Metric")
                    put("label", "当前气温")
                    put("bind", "/data/currentTemp")
                    put("unit", "°C")
                },
                "rainBar" to buildJsonObject {
                    put("type", "ChartBasic")
                    put("label", "未来降水概率（%）")
                    put("kind", "bar")
                    put("bind", "/data/rainChart")
                },
                "dayPicker" to buildJsonObject {
                    put("type", "Picker")
                    put("label", "选择关注日期")
                    put("bind", "/data/selectedDay")
                    put("options", JsonArray(dayOptions))
                },
                "table" to buildJsonObject {
                    put("type", "CompareTable")
                    put("label", "逐日对比")
                    put("bind", "/data/forecastTable")
                },
                "attribution" to buildJsonObject {
                    put("type", "Text")
                    put("style", "muted")
                    put("text", attributionLine)
                },
                "askDay" to buildJsonObject {
                    put("type", "ActionBar")
                    put("label", "按所选日期给出出行建议")
                    put("action", "ask")
                    put("fields", buildJsonArray { add(JsonPrimitive("selectedDay")) })
                },
            ),
            data = dataMap,
        )
    }

    private fun extractHost(url: String): String {
        val withoutScheme = url.substringAfter("://")
        return withoutScheme.substringBefore('/').substringBefore('?').ifEmpty { url }
    }
}

sealed interface GenUiToolExecutionResult {
    data class Success(
        val output: List<app.amber.ai.ui.UIMessagePart>,
        val surface: GenUiSurfaceSnapshot,
    ) : GenUiToolExecutionResult

    data class Failure(
        val errorMessage: String,
    ) : GenUiToolExecutionResult {
        fun toToolOutputParts(): List<app.amber.ai.ui.UIMessagePart> = listOf(
            app.amber.ai.ui.UIMessagePart.Text(
                buildJsonObject {
                    put("ok", false)
                    put("status", "error")
                    put("error", errorMessage)
                }.toString(),
            ),
        )
    }
}

data class GenUiEventSubmission(
    val summaryText: String,
    val receipt: GenUiEventReceipt,
    val eventJson: String,
)

/**
 * Android Wave 2/3 runtime coordinator bridging `DefaultRunKernel`, `ChatMessage` projection,
 * `todo_list` / `search_web` direct-binding, `genui` fence finalization, and event receipts.
 */
object GenUiAndroidRuntime {
    const val PLATFORM_NAME: String = "android"
    private const val ANDROID_LEGACY_DEFAULT_MAX_CHARS = 20_000

    /**
     * Contract W3: keep Android legacy default 20,000 for v1 widgets; v2 Live defaults to 28,000
     * unless the user explicitly configured a different cap (clamped to 1,000..65,536).
     */
    fun effectiveLiveMaxChars(setting: app.amber.core.settings.GenerativeUiSetting): Int {
        val raw = if (setting.maxWidgetCodeChars == ANDROID_LEGACY_DEFAULT_MAX_CHARS) {
            GenUiNativeContract.DEFAULT_MAX_LIVE_CHARS
        } else {
            setting.maxWidgetCodeChars
        }
        return raw.coerceIn(1_000, GenUiNativeContract.MAX_LIVE_BYTES)
    }

    /** Dual-read metadata value stored as JSON string (canonical) or JSON object (cross-end compat). */
    fun readMetadataJson(metadata: JsonObject?, key: String): String? {
        val raw = metadata?.get(key) ?: return null
        return when (raw) {
            is JsonPrimitive -> if (raw.isString) raw.content.takeIf { it.isNotBlank() } else null
            is JsonObject -> raw.toString().takeIf { it.isNotBlank() }
            else -> null
        }
    }

    fun textSurfaceJson(part: app.amber.ai.ui.UIMessagePart.Text): String? =
        readMetadataJson(part.metadata, GenUiNativeContract.SURFACE_METADATA_KEY)

    fun toolSurfaceJson(tool: app.amber.ai.ui.UIMessagePart.Tool): String? =
        tool.output.asSequence()
            .filterIsInstance<app.amber.ai.ui.UIMessagePart.Text>()
            .mapNotNull(::textSurfaceJson)
            .firstOrNull()

    fun readEventReceipt(part: app.amber.ai.ui.UIMessagePart.Text): GenUiEventReceipt? {
        val raw = readMetadataJson(part.metadata, GenUiNativeContract.EVENT_METADATA_KEY) ?: return null
        return GenUiEventReceipt.fromJsonString(raw)
    }

    fun eventReceipts(message: app.amber.ai.ui.UIMessage): List<GenUiEventReceipt> {
        if (message.role != app.amber.ai.core.MessageRole.USER) return emptyList()
        return message.parts.filterIsInstance<app.amber.ai.ui.UIMessagePart.Text>()
            .mapNotNull(::readEventReceipt)
    }

    /** Recheck the selected assistant variant and earlier receipts at local send admission. */
    fun canSubmitEvent(
        receipt: GenUiEventReceipt,
        messages: List<app.amber.ai.ui.UIMessage>,
    ): Boolean {
        if (receipt.v != GenUiNativeContract.PROTOCOL_VERSION || receipt.eventId.isBlank()) return false
        val sourceIndex = messages.indexOfLast {
            it.role == app.amber.ai.core.MessageRole.ASSISTANT && it.id.toString() == receipt.sourceMessageId
        }
        if (sourceIndex < 0) return false
        val source = messages[sourceIndex].parts.asSequence().mapNotNull { part ->
            when (part) {
                is app.amber.ai.ui.UIMessagePart.Text -> textSurfaceJson(part)
                is app.amber.ai.ui.UIMessagePart.Tool -> toolSurfaceJson(part)
                else -> null
            }
        }.mapNotNull { decodeValidatedSurface(it, GenUiNativeContract.MAX_LIVE_BYTES).snapshot }
            .firstOrNull {
                it.surfaceId == receipt.surfaceId && it.revision == receipt.revision &&
                    it.sourceMessageId == receipt.sourceMessageId
            } ?: return false
        val actionAllowed = when (source.mode) {
            GenUiNativeContract.MODE_LIVE -> receipt.action == "ask"
            GenUiNativeContract.MODE_NATIVE -> (receipt.action == "ask" || receipt.action == "submit") &&
                source.nodes.values.any {
                    (it["type"] as? JsonPrimitive)?.content == "ActionBar" &&
                        (it["action"] as? JsonPrimitive)?.content == receipt.action
                }
            else -> false
        }
        if (!actionAllowed) return false
        return messages.asSequence().drop(sourceIndex + 1).flatMap { eventReceipts(it).asSequence() }.none {
            it.sourceMessageId == receipt.sourceMessageId && it.surfaceId == receipt.surfaceId &&
                it.revision == receipt.revision &&
                (it.eventId == receipt.eventId || (receipt.action == "submit" && it.action == "submit"))
        }
    }

    fun decodeValidatedSurface(
        rawSurfaceJson: String,
        maxLiveChars: Int = GenUiNativeContract.DEFAULT_MAX_LIVE_CHARS,
    ): GenUiValidationOutcome {
        val byteCount = rawSurfaceJson.encodeToByteArray().size
        if (byteCount > GenUiNativeContract.MAX_NATIVE_BYTES) {
            return GenUiValidationOutcome(
                snapshot = null,
                fallbackText = "界面数据超出限制。",
                valid = false,
                degradedToFallback = true,
                diagnostics = GenUiValidationDiagnostics(listOf("total_bytes_exceeded"), byteCount, 0, 0),
            )
        }
        val scanErr = GenUiJsonSafetyScanner.check(rawSurfaceJson)
        if (scanErr != null) {
            return GenUiValidationOutcome(
                snapshot = null,
                fallbackText = "界面数据格式无效。",
                valid = false,
                degradedToFallback = true,
                diagnostics = GenUiValidationDiagnostics(listOf(scanErr), byteCount, 0, 0),
            )
        }
        val parsed = GenUiSurfaceSnapshot.fromJsonString(rawSurfaceJson)
            ?: return GenUiValidationOutcome(
                snapshot = null,
                fallbackText = "界面数据格式无效。",
                valid = false,
                degradedToFallback = true,
                diagnostics = GenUiValidationDiagnostics(listOf("invalid_surface_json"), byteCount, 0, 0),
            )
        return GenUiValidator.validateAndAutoFix(
            snapshot = parsed,
            isSealed = true,
            byteCount = byteCount,
            maxLiveChars = maxLiveChars,
        )
    }

    fun mergeTextMetadata(
        part: app.amber.ai.ui.UIMessagePart.Text,
        key: String,
        valueJsonString: String,
    ): app.amber.ai.ui.UIMessagePart.Text {
        val next = LinkedHashMap<String, JsonElement>(part.metadata.orEmpty())
        next[key] = JsonPrimitive(valueJsonString)
        return part.copy(metadata = JsonObject(next))
    }

    fun removeSurfaceMetadata(part: app.amber.ai.ui.UIMessagePart.Text): app.amber.ai.ui.UIMessagePart.Text {
        val current = part.metadata ?: return part
        if (GenUiNativeContract.SURFACE_METADATA_KEY !in current) return part
        val next = LinkedHashMap<String, JsonElement>(current)
        next.remove(GenUiNativeContract.SURFACE_METADATA_KEY)
        return part.copy(metadata = if (next.isEmpty()) null else JsonObject(next))
    }

    fun seedArbiterFromTurn(
        arbiter: GenUiTurnArbiter,
        messages: List<app.amber.ai.ui.UIMessage>,
        triggeringUserMessageId: kotlin.uuid.Uuid?,
    ) {
        val startIndex = if (triggeringUserMessageId == null) {
            messages.indexOfLast { it.role == app.amber.ai.core.MessageRole.USER }
        } else {
            messages.indexOfLast { it.id == triggeringUserMessageId }
        }
        if (startIndex < 0) return
        for (i in (startIndex + 1) until messages.size) {
            val msg = messages[i]
            if (msg.role != app.amber.ai.core.MessageRole.ASSISTANT) continue
            for (part in msg.parts) {
                val raw = when (part) {
                    is app.amber.ai.ui.UIMessagePart.Text -> textSurfaceJson(part)
                    is app.amber.ai.ui.UIMessagePart.Tool -> toolSurfaceJson(part)
                    else -> null
                } ?: continue
                val snap = GenUiSurfaceSnapshot.fromJsonString(raw) ?: continue
                val kind = when {
                    snap.surfaceId.startsWith("bind_") -> GenUiSurfaceSourceKind.TOOL_DIRECT_BINDING
                    snap.mode == GenUiNativeContract.MODE_LIVE -> GenUiSurfaceSourceKind.LIVE_WIDGET
                    else -> GenUiSurfaceSourceKind.NATIVE_UI
                }
                val sourceId = snap.sourceToolCallId ?: snap.surfaceId
                arbiter.markShown(
                    kind = kind,
                    sourceId = sourceId,
                    shownSurfaceId = snap.surfaceId,
                    shownRevision = snap.revision,
                )
                return
            }
        }
    }

    fun executeRenderNativeUiTool(
        arguments: String,
        toolCallId: String,
        sourceMessageId: String,
        setting: app.amber.core.settings.GenerativeUiSetting,
        arbiter: GenUiTurnArbiter?,
        scheduled: Boolean = false,
    ): GenUiToolExecutionResult {
        if (!setting.enabled || !setting.enableSemanticGeneration) {
            return GenUiToolExecutionResult.Failure("disabled: Native UI generation is disabled in settings.")
        }
        val surfaceId = "native_$toolCallId"
        if (arbiter != null) {
            val decision = arbiter.reserve(
                kind = GenUiSurfaceSourceKind.NATIVE_UI,
                sourceId = toolCallId,
                candidateSurfaceId = surfaceId,
            )
            if (decision.alreadyHandled) {
                return GenUiToolExecutionResult.Failure(ALREADY_HANDLED_FAILURE_REASON)
            }
            if (!decision.granted) {
                return GenUiToolExecutionResult.Failure("deferred: Another interactive card is being prepared for this turn.")
            }
        }
        val outcome = GenUiStreamReducer.fromRenderNativeToolInput(
            toolInputJson = arguments,
            surfaceId = surfaceId,
            sourceMessageId = sourceMessageId,
            sourceToolCallId = toolCallId,
        )
        val snapshot = outcome.snapshot
        if (!outcome.valid || snapshot == null) {
            arbiter?.releaseOrDegrade(sourceId = toolCallId)
            return GenUiToolExecutionResult.Failure(formatValidationFailure(outcome.diagnostics))
        }
        val surfaceJson = runCatching { snapshot.toJsonString() }.getOrNull()
        if (surfaceJson == null || (scheduled && CronUiContract.decode(surfaceJson) == null)) {
            arbiter?.releaseOrDegrade(sourceId = toolCallId)
            return GenUiToolExecutionResult.Failure("surface_serialization_failed: The card could not be saved.")
        }
        arbiter?.markShown(
            kind = GenUiSurfaceSourceKind.NATIVE_UI,
            sourceId = toolCallId,
            shownSurfaceId = snapshot.surfaceId,
            shownRevision = snapshot.revision,
        )
        val summaryPart = mergeTextMetadata(
            part = app.amber.ai.ui.UIMessagePart.Text(snapshot.fallback),
            key = GenUiNativeContract.SURFACE_METADATA_KEY,
            valueJsonString = surfaceJson,
        )
        return GenUiToolExecutionResult.Success(output = listOf(summaryPart), surface = snapshot)
    }

    fun executeRenderLiveWidgetTool(
        arguments: String,
        toolCallId: String,
        sourceMessageId: String,
        setting: app.amber.core.settings.GenerativeUiSetting,
        arbiter: GenUiTurnArbiter?,
        liveExecutionAllowed: Boolean = true,
        liveDocumentIssue: (GenUiSurfaceSnapshot) -> String? = { null },
    ): GenUiToolExecutionResult {
        if (!liveExecutionAllowed || !setting.enabled || !setting.enableSemanticGeneration || !setting.enableLiveWidgets) {
            return GenUiToolExecutionResult.Failure("disabled: Inline live widgets are disabled in settings.")
        }
        val surfaceId = "live_$toolCallId"
        if (arbiter != null) {
            val decision = arbiter.reserve(
                kind = GenUiSurfaceSourceKind.LIVE_WIDGET,
                sourceId = toolCallId,
                candidateSurfaceId = surfaceId,
            )
            if (decision.alreadyHandled) {
                return GenUiToolExecutionResult.Failure(ALREADY_HANDLED_FAILURE_REASON)
            }
            if (!decision.granted) {
                return GenUiToolExecutionResult.Failure("deferred: Another interactive card is being prepared for this turn.")
            }
        }
        val outcome = GenUiStreamReducer.fromRenderLiveToolInput(
            toolInputJson = arguments,
            surfaceId = surfaceId,
            sourceMessageId = sourceMessageId,
            sourceToolCallId = toolCallId,
            maxLiveChars = effectiveLiveMaxChars(setting),
        )
        val snapshot = outcome.snapshot
        if (!outcome.valid || snapshot == null) {
            arbiter?.releaseOrDegrade(sourceId = toolCallId)
            return GenUiToolExecutionResult.Failure(formatValidationFailure(outcome.diagnostics))
        }
        liveDocumentIssue(snapshot)?.let { reason ->
            arbiter?.releaseOrDegrade(sourceId = toolCallId)
            return GenUiToolExecutionResult.Failure("live_document_rejected: $reason")
        }
        val surfaceJson = runCatching { snapshot.toJsonString() }.getOrNull()
        if (surfaceJson == null) {
            arbiter?.releaseOrDegrade(sourceId = toolCallId)
            return GenUiToolExecutionResult.Failure("surface_serialization_failed: The live widget could not be saved.")
        }
        arbiter?.markShown(
            kind = GenUiSurfaceSourceKind.LIVE_WIDGET,
            sourceId = toolCallId,
            shownSurfaceId = snapshot.surfaceId,
            shownRevision = snapshot.revision,
        )
        val summaryPart = mergeTextMetadata(
            part = app.amber.ai.ui.UIMessagePart.Text(snapshot.fallback),
            key = GenUiNativeContract.SURFACE_METADATA_KEY,
            valueJsonString = surfaceJson,
        )
        return GenUiToolExecutionResult.Success(output = listOf(summaryPart), surface = snapshot)
    }

    /**
     * Projects Android `SearchOrchestrator` output (`{items:[{title,url,text,source_service,...}]}`)
     * into the cross-platform direct-binding shape `{ok:true, query, results:[{title,url,source,snippet}]}`.
     * Never reverse-parses Markdown.
     */
    fun projectAndroidSearchWebJson(rawToolOutput: String, query: String): String? {
        val root = runCatching { GenUiNativeContract.json.parseToJsonElement(rawToolOutput.trim()) as? JsonObject }.getOrNull()
            ?: return null
        if (root["results"] is JsonArray && (root["ok"] as? JsonPrimitive)?.booleanOrNull == true) {
            return rawToolOutput
        }
        val items = root["items"] as? JsonArray ?: return null
        if (items.isEmpty()) return null
        val projected = buildJsonArray {
            for (el in items) {
                val obj = el as? JsonObject ?: continue
                val title = (obj["title"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val url = (obj["url"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val source = (obj["source_service"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: (obj["source"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: ""
                val snippet = (obj["text"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: (obj["snippet"] as? JsonPrimitive)?.contentOrNull?.trim()
                    ?: ""
                add(
                    buildJsonObject {
                        put("title", title)
                        put("url", url)
                        put("source", source)
                        put("snippet", snippet.take(240))
                    },
                )
            }
        }
        if (projected.isEmpty()) return null
        return buildJsonObject {
            put("ok", true)
            put("query", query.trim())
            put("results", projected)
        }.toString()
    }

    fun attachDirectBoundSurfaceIfEligible(
        tool: app.amber.ai.ui.UIMessagePart.Tool,
        userPrompt: String,
        sourceMessageId: String,
        setting: app.amber.core.settings.GenerativeUiSetting,
        arbiter: GenUiTurnArbiter?,
    ): app.amber.ai.ui.UIMessagePart.Tool {
        if (!setting.enabled || !setting.enableToolDirectBinding) return tool
        if (!GenUiToolDirectBinder.isDirectBindableTool(tool.toolName, PLATFORM_NAME)) return tool
        val intentSetting = if (setting.enableSemanticGeneration) setting else setting.copy(enableSemanticGeneration = true)
        if (!GenerativeUiPlanner.shouldOfferAutonomousNativeUi(
                setting = intentSetting,
                messages = listOf(app.amber.ai.ui.UIMessage.user(userPrompt)),
                hasCompetingPrimarySurface = false,
            )
        ) {
            return tool
        }
        val firstTextIndex = tool.output.indexOfFirst { it is app.amber.ai.ui.UIMessagePart.Text }
        if (firstTextIndex < 0) return tool
        val rawText = (tool.output[firstTextIndex] as app.amber.ai.ui.UIMessagePart.Text).text
        val structuredJson = when (tool.toolName) {
            "search_web" -> {
                val query = runCatching {
                    (GenUiNativeContract.json.parseToJsonElement(tool.input) as? JsonObject)
                        ?.get("query")?.jsonPrimitive?.contentOrNull
                }.getOrNull().orEmpty()
                projectAndroidSearchWebJson(rawText, query) ?: return tool
            }
            "todo_list" -> rawText
            else -> return tool
        }
        val surfaceId = "bind_${tool.toolCallId}"
        val surface = GenUiToolDirectBinder.bindToolResult(
            toolName = tool.toolName,
            platform = PLATFORM_NAME,
            rawJsonOutput = structuredJson,
            userPrompt = userPrompt,
            surfaceId = surfaceId,
            sourceMessageId = sourceMessageId,
            sourceToolCallId = tool.toolCallId,
            enabled = true,
        ) ?: return tool
        val surfaceJson = runCatching { surface.toJsonString() }.getOrNull() ?: return tool
        if (arbiter != null) {
            val decision = arbiter.markShown(
                kind = GenUiSurfaceSourceKind.TOOL_DIRECT_BINDING,
                sourceId = tool.toolCallId,
                shownSurfaceId = surface.surfaceId,
                shownRevision = surface.revision,
            )
            if (!decision.granted) return tool
        }
        val updatedOutput = tool.output.toMutableList()
        val existingText = updatedOutput[firstTextIndex] as app.amber.ai.ui.UIMessagePart.Text
        updatedOutput[firstTextIndex] = mergeTextMetadata(
            part = existingText,
            key = GenUiNativeContract.SURFACE_METADATA_KEY,
            valueJsonString = surfaceJson,
        )
        return tool.copy(output = updatedOutput)
    }

    fun finalizeAssistantGenUiFences(
        messages: List<app.amber.ai.ui.UIMessage>,
        baselineMessageIds: Set<kotlin.uuid.Uuid>,
        succeeded: Boolean,
        setting: app.amber.core.settings.GenerativeUiSetting,
        allowsNativeFence: Boolean,
        allowLiveMode: Boolean = false,
        liveDocumentIssue: (GenUiSurfaceSnapshot) -> String? = { null },
    ): List<app.amber.ai.ui.UIMessage> {
        var allowSurface = succeeded && allowsNativeFence && setting.enabled && setting.enableSemanticGeneration
        if (allowSurface) {
            val alreadyHasSurface = messages.any { msg ->
                msg.role == app.amber.ai.core.MessageRole.ASSISTANT &&
                    msg.id !in baselineMessageIds &&
                    msg.parts.any { part ->
                        when (part) {
                            is app.amber.ai.ui.UIMessagePart.Tool -> toolSurfaceJson(part) != null
                            is app.amber.ai.ui.UIMessagePart.Text -> textSurfaceJson(part) != null
                            else -> false
                        }
                    }
            }
            if (alreadyHasSurface) allowSurface = false
        }
        val liveMaxChars = effectiveLiveMaxChars(setting)
        val effectiveAllowLive = allowLiveMode && setting.enableLiveWidgets
        return messages.map { message ->
            if (message.role != app.amber.ai.core.MessageRole.ASSISTANT || message.id in baselineMessageIds) {
                return@map message
            }
            var changed = false
            var partCounter = 0
            val nextParts = ArrayList<app.amber.ai.ui.UIMessagePart>(message.parts.size)
            val msgId = message.id.toString()
            for (part in message.parts) {
                if (!succeeded && part is app.amber.ai.ui.UIMessagePart.Tool && toolSurfaceJson(part) != null) {
                    nextParts.add(
                        part.copy(
                            output = part.output.map { out ->
                                if (out is app.amber.ai.ui.UIMessagePart.Text && textSurfaceJson(out) != null) {
                                    removeSurfaceMetadata(out)
                                } else {
                                    out
                                }
                            },
                        ),
                    )
                    changed = true
                    continue
                }
                if (!succeeded && part is app.amber.ai.ui.UIMessagePart.Text && textSurfaceJson(part) != null) {
                    nextParts.add(removeSurfaceMetadata(part))
                    changed = true
                    continue
                }
                if (part !is app.amber.ai.ui.UIMessagePart.Text ||
                    "genui" !in part.text ||
                    textSurfaceJson(part) != null
                ) {
                    nextParts.add(part)
                    continue
                }
                val segments = GenUiNativeBridge.splitTopLevelGenUiFences(
                    markdown = part.text,
                    surfaceIdPrefix = "fence_${msgId.take(8)}_p$partCounter",
                    sourceMessageId = msgId,
                    succeeded = allowSurface,
                    maxLiveChars = liveMaxChars,
                    allowLiveMode = effectiveAllowLive,
                )
                partCounter++
                val didSplit = segments.size > 1 ||
                    segments.any { it.surfaceJson != null } ||
                    (segments.size == 1 && segments[0].text != part.text)
                if (!didSplit) {
                    nextParts.add(part)
                    continue
                }
                changed = true
                segments.forEachIndexed { segIdx, seg ->
                    val base = if (segIdx == 0) {
                        part.copy(text = seg.text)
                    } else {
                        app.amber.ai.ui.UIMessagePart.Text(text = seg.text)
                    }
                    val surface = seg.surfaceJson?.let(GenUiSurfaceSnapshot::fromJsonString)
                    if (allowSurface && surface != null &&
                        (surface.mode != GenUiNativeContract.MODE_LIVE || liveDocumentIssue(surface) == null)
                    ) {
                        nextParts.add(
                            mergeTextMetadata(
                                part = base,
                                key = GenUiNativeContract.SURFACE_METADATA_KEY,
                                valueJsonString = checkNotNull(seg.surfaceJson),
                            ),
                        )
                        allowSurface = false
                    } else {
                        nextParts.add(base)
                    }
                }
            }
            if (!changed) message else message.copy(parts = nextParts)
        }
    }

    /**
     * Builds the validated `amber.genui.event` receipt and human-readable user message text for
     * ActionBar `submit` / `ask`. Enforces:
     * - `values` = `fields ∩ visibleDataKeys` (excluding Tabs and static Text)
     * - `derived` = displayed computed keys whose transitive dependencies contain no excluded key
     * - Blocks submission when any displayed or dependent computed formula has an evaluation error
     */
    fun buildEventSubmission(
        snapshot: GenUiSurfaceSnapshot,
        draftData: Map<String, JsonElement>,
        evalResult: GenUiEvaluationResult,
        action: String,
        actionLabel: String,
        fields: List<String>,
        eventId: String,
    ): GenUiEventSubmission? {
        if (action != "submit" && action != "ask") return null
        val visibleDataKeys = collectVisibleEditableDataKeys(snapshot)
        val allowedValues = LinkedHashMap<String, JsonElement>()
        val excludedDataKeys = HashSet<String>(snapshot.data.keys)
        for (field in fields) {
            if (field in visibleDataKeys) {
                val value = draftData[field] ?: snapshot.data[field] ?: continue
                allowedValues[field] = value
                excludedDataKeys.remove(field)
            }
        }
        val displayedComputedKeys = collectDisplayedComputedKeys(snapshot)
        val derived = LinkedHashMap<String, JsonElement>()
        for (compKey in displayedComputedKeys) {
            if (compKey in evalResult.errors) {
                return null // Block confirmation while a visible formula has an error
            }
            val deps = transitiveDataDependencies(compKey, snapshot.computed)
            if (deps.any { it in excludedDataKeys }) continue
            evalResult.values[compKey]?.let { derived[compKey] = it }
        }
        val receipt = GenUiEventReceipt(
            v = GenUiNativeContract.PROTOCOL_VERSION,
            eventId = eventId,
            surfaceId = snapshot.surfaceId,
            revision = snapshot.revision,
            sourceMessageId = snapshot.sourceMessageId,
            action = action,
            values = allowedValues,
            derived = derived,
        )
        val eventJson = receipt.toJsonString()
        val summaryText = formatEventSummaryText(snapshot, actionLabel, allowedValues, derived)
        return GenUiEventSubmission(
            summaryText = summaryText,
            receipt = receipt,
            eventJson = eventJson,
        )
    }

    fun visibleSnapshot(
        snapshot: GenUiSurfaceSnapshot,
        data: Map<String, JsonElement>,
        tabSelections: Map<String, String>,
        expanded: Map<String, Boolean> = emptyMap(),
        result: GenUiEvaluationResult = GenUiFormulaEngine.evaluate(data, snapshot.computed),
    ): GenUiSurfaceSnapshot {
        val visible = LinkedHashMap<String, JsonObject>()
        fun visit(nodeId: String) {
            val node = snapshot.nodes[nodeId] ?: return
            if (!GenUiFormulaEngine.condition(node["visibleWhen"], data, result, true) ||
                GenUiFormulaEngine.condition(node["disabledWhen"], data, result, false)) return
            visible[nodeId] = node
            if ((node["type"] as? JsonPrimitive)?.content == "Accordion" &&
                !(expanded[nodeId] ?: ((node["defaultExpanded"] as? JsonPrimitive)?.content == "true"))) return
            val tabs = (node["tabs"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            if (tabs.isNotEmpty()) {
                val boundTab = (node["bind"] as? JsonPrimitive)?.contentOrNull
                    ?.removePrefix("/data/")?.let { (data[it] as? JsonPrimitive)?.contentOrNull }
                val selectedId = tabSelections[nodeId] ?: boundTab
                val selected = tabs.firstOrNull { (it["id"] as? JsonPrimitive)?.content == selectedId }
                    ?: tabs.first()
                (selected["child"] as? JsonPrimitive)?.content?.let(::visit)
            } else {
                (node["children"] as? JsonArray).orEmpty().forEach { child ->
                    (child as? JsonPrimitive)?.content?.let(::visit)
                }
            }
        }
        visit(snapshot.root)
        return snapshot.copy(nodes = visible)
    }

    fun collectVisibleEditableDataKeys(snapshot: GenUiSurfaceSnapshot): Set<String> {
        val result = LinkedHashSet<String>()
        for ((_, node) in snapshot.nodes) {
            val type = GenUiPrimitiveType.fromWireName((node["type"] as? JsonPrimitive)?.contentOrNull) ?: continue
            // Exclude Tabs and static Text (and containers/actions)
            if (!type.isInput) continue
            val bind = (node["bind"] as? JsonPrimitive)?.contentOrNull ?: continue
            if (bind.startsWith("/data/")) {
                result.add(bind.removePrefix("/data/"))
            }
        }
        return result
    }

    fun collectDisplayedComputedKeys(snapshot: GenUiSurfaceSnapshot): Set<String> {
        val result = LinkedHashSet<String>()
        for ((_, node) in snapshot.nodes) {
            val type = GenUiPrimitiveType.fromWireName((node["type"] as? JsonPrimitive)?.contentOrNull) ?: continue
            if (!type.isDisplay) continue
            val bind = (node["bind"] as? JsonPrimitive)?.contentOrNull ?: continue
            if (bind.startsWith("/computed/")) {
                result.add(bind.removePrefix("/computed/"))
            }
        }
        return result
    }

    private fun transitiveDataDependencies(
        computedKey: String,
        computed: Map<String, JsonElement>,
    ): Set<String> {
        val dataDeps = HashSet<String>()
        val visited = HashSet<String>()
        fun walkExpr(expr: JsonElement) {
            when (expr) {
                is JsonObject -> {
                    val ref = (expr["ref"] as? JsonPrimitive)?.contentOrNull
                    if (ref != null) {
                        when {
                            ref.startsWith("/data/") -> dataDeps.add(ref.removePrefix("/data/"))
                            ref.startsWith("/computed/") -> {
                                val nextKey = ref.removePrefix("/computed/")
                                if (visited.add(nextKey)) {
                                    computed[nextKey]?.let(::walkExpr)
                                }
                            }
                        }
                    }
                    (expr["args"] as? JsonArray)?.forEach(::walkExpr)
                }
                is JsonArray -> expr.forEach(::walkExpr)
                else -> Unit
            }
        }
        if (visited.add(computedKey)) {
            computed[computedKey]?.let(::walkExpr)
        }
        return dataDeps
    }

    private fun formatEventSummaryText(
        snapshot: GenUiSurfaceSnapshot,
        actionLabel: String,
        values: Map<String, JsonElement>,
        derived: Map<String, JsonElement>,
    ): String {
        val labelByDataKey = HashMap<String, String>()
        val optionLabelsByDataKey = HashMap<String, Map<String, String>>()
        val labelByComputedKey = HashMap<String, Pair<String, String?>>()
        for ((_, node) in snapshot.nodes) {
            val bind = (node["bind"] as? JsonPrimitive)?.contentOrNull ?: continue
            val label = (node["label"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?: (node["title"] as? JsonPrimitive)?.contentOrNull?.trim()
            if (bind.startsWith("/data/")) {
                val key = bind.removePrefix("/data/")
                if (!label.isNullOrEmpty()) labelByDataKey[key] = label
                val options = (node["options"] as? JsonArray)?.mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    val id = (o["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                    val optLabel = (o["label"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                    id to optLabel
                }?.toMap()
                if (!options.isNullOrEmpty()) optionLabelsByDataKey[key] = options
            } else if (bind.startsWith("/computed/")) {
                val key = bind.removePrefix("/computed/")
                val unit = (node["unit"] as? JsonPrimitive)?.contentOrNull?.trim()
                if (!label.isNullOrEmpty()) labelByComputedKey[key] = label to unit
            }
        }
        val segments = mutableListOf<String>()
        for ((k, v) in values) {
            val fieldLabel = labelByDataKey[k] ?: k
            val optMap = optionLabelsByDataKey[k]
            val formatted = when (v) {
                is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .map { optMap?.get(it) ?: it }
                    .joinToString("、")
                    .ifEmpty { "无" }
                is JsonPrimitive -> {
                    val content = v.contentOrNull.orEmpty()
                    when {
                        v.booleanOrNull != null -> if (v.booleanOrNull == true) "开启" else "关闭"
                        optMap != null && content in optMap -> optMap.getValue(content)
                        else -> content
                    }
                }
                else -> v.toString()
            }
            segments.add("$fieldLabel：$formatted")
        }
        for ((k, v) in derived) {
            val (compLabel, unit) = labelByComputedKey[k] ?: (k to null)
            val valText = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
            val suffix = if (!unit.isNullOrEmpty()) " $unit" else ""
            segments.add("$compLabel：$valText$suffix")
        }
        val title = (snapshot.nodes[snapshot.root]?.get("title") as? JsonPrimitive)?.contentOrNull?.trim()
        val header = if (!title.isNullOrEmpty()) "【$title · $actionLabel】" else "【$actionLabel】"
        return if (segments.isEmpty()) header else "$header ${segments.joinToString("，")}"
    }

    private fun formatValidationFailure(diagnostics: GenUiValidationDiagnostics): String {
        val codes = diagnostics.codes.ifEmpty { listOf("invalid_surface") }.joinToString(", ")
        val detail = diagnostics.detail?.takeIf { it.isNotBlank() }
            ?: "Check node types, required bindings (/data/<key> for editable controls, /data/<key> or /computed/<key> for read-only displays), and ActionBar fields."
        return "$codes: $detail"
    }

    const val ALREADY_HANDLED_FAILURE_REASON: String =
        "already_handled: This turn already has an active interactive surface; keep the existing card and do not render a second one."
}
