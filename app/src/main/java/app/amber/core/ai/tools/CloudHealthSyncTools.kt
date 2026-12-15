package app.amber.core.ai.tools

import android.os.Build
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.feature.health.HealthAdapterState
import app.amber.feature.health.HealthAdapterStatus
import app.amber.feature.health.HealthSummary
import app.amber.feature.health.HealthSummaryReader
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.tools.booleanProp
import app.amber.feature.tools.enumProp
import app.amber.feature.tools.integerProp
import app.amber.feature.tools.obj
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

const val TOOL_HEALTH_SUMMARY_READ = "health_summary_read"
const val TOOL_HEALTH_DETAIL_READ = "health_detail_read"
const val ANDROID_LOCAL_HEALTH_DEVICE_ID = "android_local"

val CANONICAL_HEALTH_DETAIL_DOMAINS: List<String> = listOf(
    "sleep_stages",
    "heart_rate_series",
    "hrv_series",
    "workouts_detail",
    "vitals",
    "body_composition",
    "nutrition",
    "activity_hourly",
)

private val ISO_LOCAL_DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")

private fun isHealthDate(raw: String): Boolean =
    ISO_LOCAL_DATE_REGEX.matches(raw) && runCatching { LocalDate.parse(raw) }.isSuccess

/** Narrow Cloud Gateway reader for `/v2/health/summary` and `/v2/health/detail`. */
interface CloudHealthSyncReader {
    suspend fun getHealthSummary(
        days: Int? = null,
        startDate: String? = null,
        endDate: String? = null,
        deviceId: String? = null,
        includeWorkouts: Boolean = true,
    ): Result<JsonObject>

    suspend fun getHealthDetail(
        domain: String,
        date: String? = null,
        startDate: String? = null,
        endDate: String? = null,
        workoutId: String? = null,
        deviceId: String? = null,
    ): Result<JsonObject>
}

/** Narrow local Health Connect adapter for JVM-testable multi-source merging. */
interface LocalHealthSummarySource {
    fun status(): HealthAdapterStatus
    fun deviceName(): String
    suspend fun readSummary(days: Int): Result<HealthSummary>
}

class AndroidLocalHealthSummarySource(
    private val reader: HealthSummaryReader,
    private val deviceNameProvider: () -> String = {
        listOfNotNull(
            Build.MANUFACTURER?.trim()?.takeIf { it.isNotEmpty() },
            Build.MODEL?.trim()?.takeIf { it.isNotEmpty() },
        ).joinToString(" ").ifBlank { "Android (Health Connect)" }
    },
) : LocalHealthSummarySource {
    override fun status(): HealthAdapterStatus = reader.status()
    override fun deviceName(): String = deviceNameProvider()
    override suspend fun readSummary(days: Int): Result<HealthSummary> = reader.readSummary(days = days)
}

/** Exception thrown when Android has no paired Cloud Gateway connection. */
class CloudHealthNotPairedException : IllegalStateException("cloud_not_paired")

/**
 * Read-only L1 cross-device health summary tool (`health_summary_read`).
 * Queries Cloud `GET /v2/health/summary` (e.g. synced iOS HealthKit) and merges any
 * authorized local Android Health Connect records attributed distinctly by `sourceDevice`.
 */
fun createHealthSummaryReadTool(
    cloudReader: CloudHealthSyncReader?,
    localSource: LocalHealthSummarySource?,
    todayProvider: () -> LocalDate = { LocalDate.now(ZoneId.systemDefault()) },
): Tool = Tool(
    name = TOOL_HEALTH_SUMMARY_READ,
    description = "读取跨端同步到 Amber 云端的全项每日健康概览（如 iPhone / Apple Watch 最近 90 天的活动、心率/HRV/体征、睡眠分期、体成分、营养与训练），并按 sourceDevice 合并本机已授权的 Android Health Connect 摘要；只读不写入，无数据时诚实返回原因。",
    parameters = {
        obj(
            "days" to integerProp("可选回看天数（默认 7；云端缓存 90 天）。提供 start_date/end_date 时忽略。"),
            "start_date" to healthStringProp("可选开始日期 YYYY-MM-DD。"),
            "end_date" to healthStringProp("可选结束日期 YYYY-MM-DD。"),
            "include_workouts" to booleanProp("是否包含训练概览，默认 true。"),
            "device_id" to healthStringProp("可选：指定来源设备 ID（填 android_local 可仅查本机 Health Connect）。"),
        )
    },
    needsApproval = false,
    allowsAutoApproval = true,
    execute = { input ->
        val objInput = input as? JsonObject ?: JsonObject(emptyMap())
        val days = (objInput["days"] as? JsonPrimitive)?.intOrNull
        val startDate = (objInput["start_date"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val endDate = (objInput["end_date"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val includeWorkouts = (objInput["include_workouts"] as? JsonPrimitive)?.booleanOrNull ?: true
        val deviceId = (objInput["device_id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        if (days != null && days !in 1..365) {
            return@Tool listOf(UIMessagePart.Text(healthToolError(TOOL_HEALTH_SUMMARY_READ, "invalid_days", "days 必须在 1..365 之间。")))
        }
        if (startDate != null && !isHealthDate(startDate)) {
            return@Tool listOf(UIMessagePart.Text(healthToolError(TOOL_HEALTH_SUMMARY_READ, "invalid_start_date", "start_date 必须为 YYYY-MM-DD 格式。")))
        }
        if (endDate != null && !isHealthDate(endDate)) {
            return@Tool listOf(UIMessagePart.Text(healthToolError(TOOL_HEALTH_SUMMARY_READ, "invalid_end_date", "end_date 必须为 YYYY-MM-DD 格式。")))
        }

        val today = todayProvider()
        // The gateway defaults to UTC. Use one explicit device-local range for both sources.
        val effectiveEnd = endDate?.let(LocalDate::parse) ?: today
        val effectiveStart = startDate?.let(LocalDate::parse)
            ?: effectiveEnd.minusDays(((days ?: 7) - 1).toLong())
        if (effectiveStart > effectiveEnd || ChronoUnit.DAYS.between(effectiveStart, effectiveEnd) >= 365) {
            return@Tool listOf(UIMessagePart.Text(healthToolError(TOOL_HEALTH_SUMMARY_READ, "invalid_date_range", "日期范围须为 1 到 365 天。")))
        }

        // 1. Cloud summary query (unless explicitly requesting android_local only)
        val cloudResult: Result<JsonObject>? = when {
            deviceId == ANDROID_LOCAL_HEALTH_DEVICE_ID -> null
            cloudReader == null -> Result.failure(CloudHealthNotPairedException())
            else -> cloudReader.getHealthSummary(
                startDate = effectiveStart.toString(),
                endDate = effectiveEnd.toString(),
                deviceId = deviceId,
                includeWorkouts = includeWorkouts,
            )
        }

        val cloudPayload = cloudResult?.getOrNull()
        val cloudError = cloudResult?.exceptionOrNull()
        val cloudStatus = classifyCloudReadStatus(
            skipped = deviceId == ANDROID_LOCAL_HEALTH_DEVICE_ID,
            payload = cloudPayload,
            error = cloudError,
            hasData = cloudPayload?.get("days")?.let { it as? JsonArray }?.isNotEmpty() == true,
        )

        // 2. Local Android Health Connect merge (when not filtering to a remote device)
        val shouldReadLocal = localSource != null && (deviceId == null || deviceId == ANDROID_LOCAL_HEALTH_DEVICE_ID)
        val localAdapterStatus = if (shouldReadLocal) localSource.status() else null
        var localSummary: HealthSummary? = null
        var localStatusLabel = if (!shouldReadLocal) {
            "skipped_by_device_filter"
        } else {
            when (localAdapterStatus?.state) {
                HealthAdapterState.READY -> "ready"
                HealthAdapterState.AUTHORIZATION_REQUIRED -> "authorization_required"
                HealthAdapterState.UNSUPPORTED -> "unsupported"
                HealthAdapterState.SERVICE_UNAVAILABLE -> "service_unavailable"
                else -> "unavailable"
            }
        }
        var localReadError: String? = null
        if (shouldReadLocal && localAdapterStatus?.state == HealthAdapterState.READY) {
            val localLookbackDays = (ChronoUnit.DAYS.between(effectiveStart, today).toInt() + 1).coerceIn(1, 30)
            val localRes = localSource.readSummary(days = localLookbackDays)
            localRes.fold(
                onSuccess = { summary ->
                    localSummary = summary
                    val hasAnyLocalMetric = summary.days.any { day ->
                        !day.date.isBefore(effectiveStart) && !day.date.isAfter(effectiveEnd) &&
                            (day.steps > 0L || day.heartRateBpm != null || day.sleepHours > 0.0 || day.weightKg != null)
                    }
                    localStatusLabel = if (hasAnyLocalMetric) "ok" else "empty"
                },
                onFailure = { err ->
                    localStatusLabel = "error"
                    localReadError = err.message ?: "local_health_read_failed"
                },
            )
        }

        // 3. Merge sourceDevices & days distinctly by sourceDevice
        val cloudSourceDevices = (cloudPayload?.get("sourceDevices") as? JsonArray)?.toList().orEmpty()
        val mergedSourceDevices = buildJsonArray {
            cloudSourceDevices.forEach { add(it) }
            if (localStatusLabel == "ok" && localSource != null) {
                add(buildJsonObject {
                    put("deviceId", ANDROID_LOCAL_HEALTH_DEVICE_ID)
                    put("deviceName", localSource.deviceName())
                    put("platform", "android")
                    put("source", "local_health_connect")
                })
            }
        }

        val cloudDevices = cloudSourceDevices.filterIsInstance<JsonObject>()
        val mergedDays = buildJsonArray {
            val cloudDays = (cloudPayload?.get("days") as? JsonArray).orEmpty()
            cloudDays.forEach { element ->
                val dayObj = element as? JsonObject
                if (dayObj == null) {
                    add(element)
                } else {
                    add(buildJsonObject {
                        dayObj.forEach { (k, v) -> put(k, v) }
                        if ("source" !in dayObj) put("source", "cloud_sync")
                        if ("sourceDevice" !in dayObj) {
                            val id = dayObj["deviceId"]
                            val device = if (id == null) cloudDevices.singleOrNull()
                                else cloudDevices.firstOrNull { it["deviceId"] == id }
                            if (device != null) put("sourceDevice", device)
                        }
                    })
                }
            }

            if (localStatusLabel == "ok" && localSummary != null && localSource != null) {
                val localDeviceObj = buildJsonObject {
                    put("deviceId", ANDROID_LOCAL_HEALTH_DEVICE_ID)
                    put("deviceName", localSource.deviceName())
                    put("platform", "android")
                    put("source", "local_health_connect")
                }
                localSummary!!.days
                    .filter { day ->
                        !day.date.isBefore(effectiveStart) && !day.date.isAfter(effectiveEnd) &&
                            (day.steps > 0L || day.heartRateBpm != null || day.sleepHours > 0.0 || day.weightKg != null)
                    }
                    .forEach { day ->
                        add(buildJsonObject {
                            put("date", day.date.format(DateTimeFormatter.ISO_LOCAL_DATE))
                            put("source", "local_health_connect")
                            put("sourceDevice", localDeviceObj)
                            putJsonObject("activity") {
                                if (day.steps > 0L) put("steps", day.steps)
                            }
                            if (day.heartRateBpm != null) {
                                putJsonObject("heartAndVitals") {
                                    put("heartRateAvgBpm", day.heartRateBpm)
                                }
                            }
                            if (day.sleepHours > 0.0) {
                                putJsonObject("sleep") {
                                    put("totalAsleepMinutes", day.sleepHours * 60.0)
                                }
                            }
                            if (day.weightKg != null) {
                                putJsonObject("bodyAndLifestyle") {
                                    put("bodyMassKg", day.weightKg)
                                }
                            }
                        })
                    }
            }
        }

        val outsideCacheWindow = (cloudPayload?.get("outsideCacheWindow") as? JsonPrimitive)?.booleanOrNull == true
        val cacheWindowDays = (cloudPayload?.get("cacheWindowDays") as? JsonPrimitive)?.intOrNull ?: 90
        val coverageNote = buildSummaryCoverageNote(
            cloudStatus = cloudStatus,
            cloudError = cloudError,
            localStatus = localStatusLabel,
            localError = localReadError,
            outsideCacheWindow = outsideCacheWindow,
            cacheWindowDays = cacheWindowDays,
            hasMergedDays = mergedDays.isNotEmpty(),
        )

        val response = buildJsonObject {
            put("ok", true)
            put("tool", TOOL_HEALTH_SUMMARY_READ)
            put("schemaVersion", 1)
            put("range", cloudPayload?.get("range") ?: buildJsonObject {
                put("startDate", effectiveStart.format(DateTimeFormatter.ISO_LOCAL_DATE))
                put("endDate", effectiveEnd.format(DateTimeFormatter.ISO_LOCAL_DATE))
            })
            put("cacheWindowDays", cacheWindowDays)
            put("outsideCacheWindow", outsideCacheWindow)
            put("cloudStatus", cloudStatus)
            put("localHealthConnectStatus", localStatusLabel)
            put("sourceDevices", mergedSourceDevices)
            put("days", mergedDays)
            if (coverageNote != null) {
                put("coverage_note", coverageNote)
            }
        }
        listOf(UIMessagePart.Text(response.toString()))
    },
)

/**
 * Read-only L1 cross-device health detail tool (`health_detail_read`).
 * Queries Cloud `GET /v2/health/detail` for the 8 canonical detail domains.
 */
fun createHealthDetailReadTool(
    cloudReader: CloudHealthSyncReader?,
    todayProvider: () -> LocalDate = { LocalDate.now(ZoneId.systemDefault()) },
): Tool = Tool(
    name = TOOL_HEALTH_DETAIL_READ,
    description = "读取跨端同步到 Amber 云端的按域健康明细（最近 30 天：sleep_stages 睡眠分期、heart_rate_series 心率序列、hrv_series HRV 序列、workouts_detail 训练明细、vitals 体征、body_composition 体成分、nutrition 营养正念、activity_hourly 每小时活动）；只读不写入，无数据时诚实返回原因。",
    parameters = {
        obj(
            "domain" to enumProp(
                description = "必填健康明细域。",
                values = CANONICAL_HEALTH_DETAIL_DOMAINS,
            ),
            "date" to healthStringProp("可选单日 YYYY-MM-DD（未传 start_date/end_date 时默认今天）。"),
            "start_date" to healthStringProp("可选开始日期 YYYY-MM-DD（最多跨 31 天）。"),
            "end_date" to healthStringProp("可选结束日期 YYYY-MM-DD。"),
            "workout_id" to healthStringProp("可选训练 UUID，用于过滤 workouts_detail。"),
            "bucket_minutes" to integerProp("期望的心率分桶分钟数 5..60，云端缓存保留来源设备的实际粒度。"),
            "limit" to integerProp("可选返回分片条数上限 1..200，默认 50。"),
            "device_id" to healthStringProp("可选：指定来源设备 ID。"),
            required = listOf("domain"),
        )
    },
    needsApproval = false,
    allowsAutoApproval = true,
    execute = { input ->
        val objInput = input as? JsonObject ?: JsonObject(emptyMap())
        val domain = (objInput["domain"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (domain !in CANONICAL_HEALTH_DETAIL_DOMAINS) {
            return@Tool listOf(
                UIMessagePart.Text(
                    healthToolError(
                        TOOL_HEALTH_DETAIL_READ,
                        "invalid_health_domain",
                        "domain 必须为 ${CANONICAL_HEALTH_DETAIL_DOMAINS.joinToString(", ")} 之一。",
                    ),
                ),
            )
        }
        val date = (objInput["date"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val startDate = (objInput["start_date"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val endDate = (objInput["end_date"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val workoutId = (objInput["workout_id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val limit = ((objInput["limit"] as? JsonPrimitive)?.intOrNull ?: 50).coerceIn(1, 200)
        val deviceId = (objInput["device_id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        for ((field, value) in listOf("date" to date, "start_date" to startDate, "end_date" to endDate)) {
            if (value != null && !isHealthDate(value)) {
                return@Tool listOf(
                    UIMessagePart.Text(healthToolError(TOOL_HEALTH_DETAIL_READ, "invalid_$field", "$field 必须为 YYYY-MM-DD 格式。")),
                )
            }
        }
        val today = todayProvider()
        val effectiveDate: String?
        val effectiveStartDate: String?
        val effectiveEndDate: String?
        if (startDate != null || endDate != null) {
            // The gateway defaults to UTC; resolve explicit device-local bounds for partial ranges too.
            val parsedEnd = endDate?.let(LocalDate::parse) ?: today
            val parsedStart = startDate?.let(LocalDate::parse) ?: parsedEnd
            if (parsedStart > parsedEnd || ChronoUnit.DAYS.between(parsedStart, parsedEnd) >= 31) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        healthToolError(
                            TOOL_HEALTH_DETAIL_READ,
                            "invalid_date_range",
                            "日期范围须为 1 到 31 天。",
                        ),
                    ),
                )
            }
            effectiveDate = null
            effectiveStartDate = parsedStart.toString()
            effectiveEndDate = parsedEnd.toString()
        } else {
            effectiveDate = date ?: today.toString()
            effectiveStartDate = null
            effectiveEndDate = null
        }

        val cloudResult = if (cloudReader == null) {
            Result.failure(CloudHealthNotPairedException())
        } else {
            cloudReader.getHealthDetail(
                domain = domain,
                date = effectiveDate,
                startDate = effectiveStartDate,
                endDate = effectiveEndDate,
                workoutId = workoutId,
                deviceId = deviceId,
            )
        }

        val payload = cloudResult.getOrNull()
        val error = cloudResult.exceptionOrNull()
        val rawItems = (payload?.get("items") as? JsonArray).orEmpty()
        val cappedItems = buildJsonArray {
            rawItems.take(limit).forEach { add(it) }
        }
        val cloudStatus = classifyCloudReadStatus(
            skipped = false,
            payload = payload,
            error = error,
            hasData = cappedItems.isNotEmpty(),
        )
        val outsideCacheWindow = (payload?.get("outsideCacheWindow") as? JsonPrimitive)?.booleanOrNull == true
        val cacheWindowDays = (payload?.get("cacheWindowDays") as? JsonPrimitive)?.intOrNull ?: 30
        val requestedBucket = (objInput["bucket_minutes"] as? JsonPrimitive)?.intOrNull
        val bucketNote = if (domain == "heart_rate_series" && requestedBucket != null && cappedItems.any { item ->
            val data = (item as? JsonObject)?.get("payload") as? JsonObject
            (data?.get("bucketMinutes") as? JsonPrimitive)?.intOrNull != requestedBucket
        }) {
            "云端仅提供来源设备同步的心率分桶，请以各记录的 bucketMinutes 为准，未按请求的 $requestedBucket 分钟重新分桶。"
        } else null
        val coverageNote = buildDetailCoverageNote(
            domain = domain,
            cloudStatus = cloudStatus,
            cloudError = error,
            outsideCacheWindow = outsideCacheWindow,
            cacheWindowDays = cacheWindowDays,
        )

        val response = buildJsonObject {
            put("ok", true)
            put("tool", TOOL_HEALTH_DETAIL_READ)
            put("schemaVersion", 1)
            put("domain", domain)
            payload?.get("range")?.let { put("range", it) }
            put("cacheWindowDays", cacheWindowDays)
            put("outsideCacheWindow", outsideCacheWindow)
            put("cloudStatus", cloudStatus)
            put("sourceDevices", payload?.get("sourceDevices") ?: JsonArray(emptyList()))
            put("items", cappedItems)
            if (rawItems.size > cappedItems.size) {
                put("truncated", true)
                put("totalItems", rawItems.size)
            }
            if (coverageNote != null || bucketNote != null) {
                put("coverage_note", listOfNotNull(coverageNote, bucketNote).joinToString(" "))
            }
        }
        listOf(UIMessagePart.Text(response.toString()))
    },
)

private fun healthStringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun healthToolError(tool: String, error: String, reason: String): String = buildJsonObject {
    put("ok", false)
    put("tool", tool)
    put("error", error)
    put("reason", reason)
}.toString()

private fun classifyCloudReadStatus(
    skipped: Boolean,
    payload: JsonObject?,
    error: Throwable?,
    hasData: Boolean,
): String {
    if (skipped) return "skipped_by_device_filter"
    if (payload != null) return if (hasData) "ok" else "empty"
    return when (error) {
        is CloudHealthNotPairedException -> "not_paired"
        is MacGatewayException.NotFound -> "endpoint_unavailable"
        is MacGatewayException.Unauthorized -> "unauthorized"
        is MacGatewayException.Unreachable -> "unreachable"
        else -> "error"
    }
}

private fun buildSummaryCoverageNote(
    cloudStatus: String,
    cloudError: Throwable?,
    localStatus: String,
    localError: String?,
    outsideCacheWindow: Boolean,
    cacheWindowDays: Int,
    hasMergedDays: Boolean,
): String? {
    val notes = mutableListOf<String>()
    when (cloudStatus) {
        "not_paired" -> notes += "尚未配对 Amber 云端网关，无法读取 iPhone 等跨端同步的健康数据。"
        "endpoint_unavailable" -> notes += "已配对的 Amber 云端版本暂未提供 /v2/health/summary 接口，请升级云端后重试。"
        "unauthorized" -> notes += "Amber 云端配对凭据已失效，请重新配对后再读取云端健康数据。"
        "unreachable" -> notes += "暂时无法连接 Amber 云端网关，无法读取跨端同步的健康数据。"
        "error" -> notes += "读取云端健康数据失败（${cloudError?.message ?: "unknown"}）。"
        "empty" -> notes += "云端当前时间段没有已同步的健康概览（云端缓存窗口 ${cacheWindowDays} 天；请确认 iPhone 端已开启「同步健康数据到 Amber 云端」）。"
        "ok" -> if (outsideCacheWindow) {
            notes += "所查日期部分超出云端 ${cacheWindowDays} 天缓存窗口，仅返回窗口内已同步的数据。"
        }
    }
    if (!hasMergedDays) {
        when (localStatus) {
            "authorization_required" -> notes += "本机 Android Health Connect 尚未授权，故未包含本机数据。"
            "unsupported" -> notes += "本机 Android 版本不支持 Health Connect。"
            "service_unavailable" -> notes += "本机 Health Connect 服务不可用。"
            "empty" -> notes += "本机 Android Health Connect 在所选时间段内无记录。"
            "error" -> notes += "读取本机 Android Health Connect 失败（${localError ?: "unknown"}）。"
        }
    }
    return notes.takeIf { it.isNotEmpty() }?.joinToString(" ")
}

private fun buildDetailCoverageNote(
    domain: String,
    cloudStatus: String,
    cloudError: Throwable?,
    outsideCacheWindow: Boolean,
    cacheWindowDays: Int,
): String? = when (cloudStatus) {
    "not_paired" -> "尚未配对 Amber 云端网关，无法读取 $domain 健康明细（Android 本机 Health Connect 当前不包含高分辨率分域明细）。"
    "endpoint_unavailable" -> "已配对的 Amber 云端版本暂未提供 /v2/health/detail 接口，请升级云端后重试。"
    "unauthorized" -> "Amber 云端配对凭据已失效，请重新配对后再读取 $domain 明细。"
    "unreachable" -> "暂时无法连接 Amber 云端网关，无法读取 $domain 明细。"
    "error" -> "读取云端 $domain 明细失败（${cloudError?.message ?: "unknown"}）。"
    "empty" -> "云端当前时间段无已同步的 $domain 明细（云端明细缓存窗口 ${cacheWindowDays} 天；请确认 iPhone 端已开启「同步健康数据到 Amber 云端」且该健康类别已授权）。"
    "ok" -> if (outsideCacheWindow) {
        "所查日期超出云端 ${cacheWindowDays} 天明细缓存窗口，仅返回窗口内已同步的 $domain 明细。"
    } else null
    else -> null
}
