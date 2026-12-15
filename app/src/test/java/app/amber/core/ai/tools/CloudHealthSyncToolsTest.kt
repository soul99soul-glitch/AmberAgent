package app.amber.core.ai.tools

import app.amber.ai.ui.UIMessagePart
import app.amber.feature.health.HealthAdapterState
import app.amber.feature.health.HealthAdapterStatus
import app.amber.feature.health.HealthDailySummary
import app.amber.feature.health.HealthSummary
import app.amber.feature.health.HealthWeeklySummary
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.tools.Capability
import app.amber.feature.tools.ToolRegistry
import app.amber.feature.tools.ToolRisk
import app.amber.feature.tools.capabilityForTool
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudHealthSyncToolsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `health_summary_read and health_detail_read are L1 read-only approval-free and mapped to HEALTH_READ`() {
        val summaryTool = createHealthSummaryReadTool(cloudReader = null, localSource = null)
        val detailTool = createHealthDetailReadTool(cloudReader = null)
        val registry = ToolRegistry.from(listOf(summaryTool, detailTool))

        for (name in listOf(TOOL_HEALTH_SUMMARY_READ, TOOL_HEALTH_DETAIL_READ)) {
            assertEquals(Capability.HEALTH_READ, capabilityForTool(name))
            val policy = registry.evaluateInvocation(name, buildJsonObject {})!!
            assertFalse("$name must not mutate", policy.mutates)
            assertFalse("$name must not require approval", policy.needsApproval)
            assertEquals(ToolRisk.Normal, policy.risk)
            assertEquals("L1", policy.riskLevel)
        }
    }

    @Test
    fun `health_summary_read merges cloud iOS data and local Android Health Connect distinctly by sourceDevice`() = runBlocking {
        val cloudPayload = json.parseToJsonElement(
            """
            {
              "ok": true,
              "schemaVersion": 1,
              "range": { "startDate": "2026-12-14", "endDate": "2026-12-15" },
              "cacheWindowDays": 90,
              "outsideCacheWindow": false,
              "sourceDevices": [
                { "deviceId": "dev-ios-2", "deviceName": "iPad", "platform": "ios" },
                { "deviceId": "dev-ios-1", "deviceName": "iPhone 18 Pro", "platform": "ios", "lastSyncedAtEpochMs": 1797349200000 }
              ],
              "days": [
                {
                  "date": "2026-12-15",
                  "deviceId": "dev-ios-1",
                  "capturedAtEpochMs": 1797349200000,
                  "activity": { "steps": 9420 },
                  "sleep": { "totalAsleepMinutes": 452.0 }
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject

        var queriedRange: Pair<String?, String?>? = null
        val fakeCloud = object : CloudHealthSyncReader {
            override suspend fun getHealthSummary(
                days: Int?,
                startDate: String?,
                endDate: String?,
                deviceId: String?,
                includeWorkouts: Boolean,
            ): Result<JsonObject> {
                queriedRange = startDate to endDate
                return Result.success(cloudPayload)
            }

            override suspend fun getHealthDetail(
                domain: String,
                date: String?,
                startDate: String?,
                endDate: String?,
                workoutId: String?,
                deviceId: String?,
            ): Result<JsonObject> = error("unused")
        }

        val fakeLocal = object : LocalHealthSummarySource {
            override fun status() = HealthAdapterStatus(HealthAdapterState.READY, "ready")
            override fun deviceName() = "Xiaomi M261DB"
            override suspend fun readSummary(days: Int): Result<HealthSummary> = Result.success(
                HealthSummary(
                    days = listOf(
                        HealthDailySummary(
                            date = LocalDate.of(2026, 12, 15),
                            steps = 3210L,
                            heartRateBpm = 71.0,
                            sleepHours = 0.0,
                            weightKg = 68.5,
                        ),
                    ),
                    weekly = HealthWeeklySummary(steps = 3210L, averageHeartRateBpm = 71.0, sleepHours = 0.0, latestWeightKg = 68.5),
                ),
            )
        }

        val tool = createHealthSummaryReadTool(
            cloudReader = fakeCloud,
            localSource = fakeLocal,
            todayProvider = { LocalDate.of(2026, 12, 15) },
        )
        val out = (tool.execute(buildJsonObject { put("days", 2) }).single() as UIMessagePart.Text).text
        val root = json.parseToJsonElement(out).jsonObject

        assertEquals("2026-12-14" to "2026-12-15", queriedRange)
        assertTrue(root["ok"]!!.jsonPrimitive.boolean)
        assertEquals("ok", root["cloudStatus"]!!.jsonPrimitive.content)
        assertEquals("ok", root["localHealthConnectStatus"]!!.jsonPrimitive.content)

        val devices = root["sourceDevices"]!!.jsonArray
        assertEquals(3, devices.size)
        assertEquals("dev-ios-1", devices[1].jsonObject["deviceId"]!!.jsonPrimitive.content)
        assertEquals(ANDROID_LOCAL_HEALTH_DEVICE_ID, devices[2].jsonObject["deviceId"]!!.jsonPrimitive.content)

        val days = root["days"]!!.jsonArray
        assertEquals(2, days.size)
        assertEquals("cloud_sync", days[0].jsonObject["source"]!!.jsonPrimitive.content)
        assertEquals("dev-ios-1", days[0].jsonObject["sourceDevice"]!!.jsonObject["deviceId"]!!.jsonPrimitive.content)
        assertEquals("local_health_connect", days[1].jsonObject["source"]!!.jsonPrimitive.content)
        assertEquals("Xiaomi M261DB", days[1].jsonObject["sourceDevice"]!!.jsonObject["deviceName"]!!.jsonPrimitive.content)
        assertEquals(3210, days[1].jsonObject["activity"]!!.jsonObject["steps"]!!.jsonPrimitive.int)
    }

    @Test
    fun `health tools reject nonexistent calendar dates before reading either source`() = runBlocking {
        val input = buildJsonObject {
            put("domain", "sleep_stages")
            put("start_date", "2026-02-30")
        }
        for (tool in listOf(createHealthSummaryReadTool(null, null), createHealthDetailReadTool(null))) {
            val result = (tool.execute(input).single() as UIMessagePart.Text).text
            assertEquals("invalid_start_date", json.parseToJsonElement(result).jsonObject["error"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `health_summary_read honestly reports when cloud has no synced data and local is unauthorized`() = runBlocking {
        val emptyCloud = json.parseToJsonElement(
            """
            {
              "ok": true,
              "schemaVersion": 1,
              "range": { "startDate": "2026-12-09", "endDate": "2026-12-15" },
              "cacheWindowDays": 90,
              "outsideCacheWindow": false,
              "sourceDevices": [],
              "days": []
            }
            """.trimIndent(),
        ).jsonObject
        val fakeCloud = object : CloudHealthSyncReader {
            override suspend fun getHealthSummary(
                days: Int?,
                startDate: String?,
                endDate: String?,
                deviceId: String?,
                includeWorkouts: Boolean,
            ) = Result.success(emptyCloud)

            override suspend fun getHealthDetail(
                domain: String,
                date: String?,
                startDate: String?,
                endDate: String?,
                workoutId: String?,
                deviceId: String?,
            ) = Result.failure<JsonObject>(CloudHealthNotPairedException())
        }
        val unauthorizedLocal = object : LocalHealthSummarySource {
            override fun status() = HealthAdapterStatus(HealthAdapterState.AUTHORIZATION_REQUIRED, "need auth")
            override fun deviceName() = "Pixel"
            override suspend fun readSummary(days: Int) = error("must not call when unauthorized")
        }

        val tool = createHealthSummaryReadTool(fakeCloud, unauthorizedLocal, todayProvider = { LocalDate.of(2026, 12, 15) })
        val out = (tool.execute(buildJsonObject {}).single() as UIMessagePart.Text).text
        val root = json.parseToJsonElement(out).jsonObject

        assertTrue(root["ok"]!!.jsonPrimitive.boolean)
        assertEquals("empty", root["cloudStatus"]!!.jsonPrimitive.content)
        assertEquals("authorization_required", root["localHealthConnectStatus"]!!.jsonPrimitive.content)
        assertTrue(root["days"]!!.jsonArray.isEmpty())
        val note = root["coverage_note"]!!.jsonPrimitive.content
        assertTrue(note.contains("同步健康数据到 Amber 云端"))
        assertTrue(note.contains("Health Connect 尚未授权"))
    }

    @Test
    fun `health_detail_read validates domain, forwards query, and handles not paired honestly`() = runBlocking {
        val unPairedTool = createHealthDetailReadTool(cloudReader = null)
        val badDomainOut = (unPairedTool.execute(buildJsonObject { put("domain", "invalid_domain") }).single() as UIMessagePart.Text).text
        assertFalse(json.parseToJsonElement(badDomainOut).jsonObject["ok"]!!.jsonPrimitive.boolean)

        val notPairedOut = (unPairedTool.execute(buildJsonObject { put("domain", "sleep_stages") }).single() as UIMessagePart.Text).text
        val notPairedRoot = json.parseToJsonElement(notPairedOut).jsonObject
        assertTrue(notPairedRoot["ok"]!!.jsonPrimitive.boolean)
        assertEquals("not_paired", notPairedRoot["cloudStatus"]!!.jsonPrimitive.content)
        assertTrue(notPairedRoot["coverage_note"]!!.jsonPrimitive.content.contains("尚未配对"))

        var capturedDate: String? = null
        var capturedDomain: String? = null
        var capturedWorkoutId: String? = null
        val cloudDetail = json.parseToJsonElement(
            """
            {
              "ok": true,
              "schemaVersion": 1,
              "domain": "workouts_detail",
              "range": { "startDate": "2026-12-15", "endDate": "2026-12-15" },
              "cacheWindowDays": 30,
              "outsideCacheWindow": false,
              "sourceDevices": [{ "deviceId": "dev-ios-1", "deviceName": "iPhone 18 Pro", "platform": "ios" }],
              "items": [
                { "deviceId": "dev-ios-1", "date": "2026-12-15", "domain": "workouts_detail", "capturedAtEpochMs": 1797349200000, "payload": { "workouts": [] } }
              ]
            }
            """.trimIndent(),
        ).jsonObject
        val detailTool = createHealthDetailReadTool(
            todayProvider = { LocalDate.of(2026, 12, 16) },
            cloudReader = object : CloudHealthSyncReader {
                override suspend fun getHealthSummary(days: Int?, startDate: String?, endDate: String?, deviceId: String?, includeWorkouts: Boolean) =
                    Result.failure<JsonObject>(MacGatewayException.NotFound("not_found"))

                override suspend fun getHealthDetail(domain: String, date: String?, startDate: String?, endDate: String?, workoutId: String?, deviceId: String?): Result<JsonObject> {
                    capturedDate = date
                    capturedDomain = domain
                    capturedWorkoutId = workoutId
                    if (domain == "heart_rate_series") {
                        return Result.success(json.parseToJsonElement(
                            """{"items":[{"payload":{"bucketMinutes":15,"buckets":[]}}]}""",
                        ).jsonObject)
                    }
                    return Result.success(cloudDetail)
                }
            },
        )
        val okOut = (detailTool.execute(buildJsonObject {
            put("domain", "workouts_detail")
            put("date", "2026-12-15")
            put("workout_id", "uuid-workout-1")
        }).single() as UIMessagePart.Text).text
        val okRoot = json.parseToJsonElement(okOut).jsonObject
        assertEquals("uuid-workout-1", capturedWorkoutId)
        assertEquals("2026-12-15", capturedDate)
        detailTool.execute(buildJsonObject { put("domain", "workouts_detail") })
        assertEquals("2026-12-16", capturedDate)
        assertEquals("workouts_detail", capturedDomain)
        assertEquals("ok", okRoot["cloudStatus"]!!.jsonPrimitive.content)
        assertEquals(1, okRoot["items"]!!.jsonArray.size)

        val heart = detailTool.execute(buildJsonObject {
            put("domain", "heart_rate_series")
            put("bucket_minutes", 5)
        }).single() as UIMessagePart.Text
        val series = json.parseToJsonElement(heart.text).jsonObject
        assertTrue(series["coverage_note"]!!.jsonPrimitive.content.contains("5 分钟"))
        assertEquals(15, series["items"]!!.jsonArray.single().jsonObject["payload"]!!.jsonObject["bucketMinutes"]!!.jsonPrimitive.int)
    }

    @Test
    fun `health_detail_read resolves explicit local bounds for partial ranges and rejects spans over 31 days`() = runBlocking {
        var capturedRange: Triple<String?, String?, String?>? = null
        val detailTool = createHealthDetailReadTool(
            todayProvider = { LocalDate.of(2026, 12, 16) },
            cloudReader = object : CloudHealthSyncReader {
                override suspend fun getHealthSummary(days: Int?, startDate: String?, endDate: String?, deviceId: String?, includeWorkouts: Boolean) =
                    error("unused")

                override suspend fun getHealthDetail(domain: String, date: String?, startDate: String?, endDate: String?, workoutId: String?, deviceId: String?): Result<JsonObject> {
                    capturedRange = Triple(date, startDate, endDate)
                    return Result.success(buildJsonObject { put("items", kotlinx.serialization.json.JsonArray(emptyList())) })
                }
            },
        )

        detailTool.execute(buildJsonObject {
            put("domain", "sleep_stages")
            put("start_date", "2026-12-16")
        })
        assertEquals(Triple(null, "2026-12-16", "2026-12-16"), capturedRange)

        capturedRange = null
        val tooWideOut = (detailTool.execute(buildJsonObject {
            put("domain", "sleep_stages")
            put("start_date", "2026-11-01")
            put("end_date", "2026-12-16")
        }).single() as UIMessagePart.Text).text
        assertEquals("invalid_date_range", json.parseToJsonElement(tooWideOut).jsonObject["error"]?.jsonPrimitive?.content)
        assertEquals(null, capturedRange)
    }
}
