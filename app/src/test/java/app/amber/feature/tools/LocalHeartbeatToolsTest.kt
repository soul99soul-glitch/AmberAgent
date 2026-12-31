package app.amber.feature.tools

import app.amber.ai.ui.UIMessagePart
import app.amber.core.service.describeToolActivityNaturally
import app.amber.feature.proactive.heartbeat.InMemoryLocalHeartbeatStorage
import app.amber.feature.proactive.heartbeat.LocalHeartbeatAlarmOperations
import app.amber.feature.proactive.heartbeat.LocalHeartbeatConfig
import app.amber.feature.proactive.heartbeat.LocalHeartbeatDecisionCode
import app.amber.feature.proactive.heartbeat.LocalHeartbeatRuntimeState
import app.amber.feature.proactive.heartbeat.LocalHeartbeatScheduleMode
import app.amber.feature.proactive.heartbeat.LocalHeartbeatScheduler
import app.amber.feature.proactive.heartbeat.LocalHeartbeatSnapshot
import app.amber.feature.proactive.heartbeat.LocalHeartbeatStore
import app.amber.feature.proactive.heartbeat.LocalHeartbeatWorkOperations
import app.amber.feature.runtime.PermissionDecisionAction
import app.amber.feature.runtime.PermissionDecisionResolver
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class LocalHeartbeatToolsTest {

    private val json = Json { ignoreUnknownKeys = true }

    private class FakeAlarmOps : LocalHeartbeatAlarmOperations {
        val scheduled = mutableListOf<Long>()
        var cancelCount = 0

        override fun scheduleExact(triggerAtEpochMs: Long) {
            scheduled += triggerAtEpochMs
        }

        override fun cancel() {
            cancelCount++
        }
    }

    private class FakeWorkOps : LocalHeartbeatWorkOperations {
        val fallbackDelays = mutableListOf<Long>()
        var cancelFallbackCount = 0
        val immediateReasons = mutableListOf<String>()

        override suspend fun scheduleDelayedFallback(delayMs: Long) {
            fallbackDelays += delayMs
        }

        override suspend fun cancelFallback() {
            cancelFallbackCount++
        }

        override suspend fun enqueueImmediateTick(reason: String) {
            immediateReasons += reason
        }
    }

    private fun createHarness(
        initial: LocalHeartbeatSnapshot = LocalHeartbeatSnapshot(),
        exactAlarmAllowed: Boolean = true,
        nowMs: Long = Instant.parse("2026-11-29T10:00:00Z").toEpochMilli(),
        zoneId: ZoneId = ZoneOffset.UTC,
    ): Harness {
        val store = LocalHeartbeatStore(InMemoryLocalHeartbeatStorage(initial))
        val alarms = FakeAlarmOps()
        val works = FakeWorkOps()
        val scheduler = LocalHeartbeatScheduler(
            store = store,
            alarmOperations = alarms,
            workOperations = works,
            exactAlarmAllowed = { exactAlarmAllowed },
            nowProvider = { nowMs },
        )
        val tools = LocalHeartbeatTools(
            store = store,
            scheduler = scheduler,
            zoneIdProvider = { zoneId },
        )
        return Harness(store, scheduler, alarms, works, tools)
    }

    private data class Harness(
        val store: LocalHeartbeatStore,
        val scheduler: LocalHeartbeatScheduler,
        val alarms: FakeAlarmOps,
        val works: FakeWorkOps,
        val tools: LocalHeartbeatTools,
    )

    internal fun toolsForAppConfig() = createHarness().tools

    private fun parsePayload(parts: List<UIMessagePart>): JsonObject {
        val text = (parts.single() as UIMessagePart.Text).text
        return json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun `all proactive check-in tools are approval-free both directly and through ToolRegistry`() {
        val harness = createHarness()
        val rawTools = harness.tools.getTools()
        assertEquals(
            setOf("proactive_checkin_status", "proactive_checkin_configure", "proactive_checkin_run_now"),
            rawTools.map { it.name }.toSet(),
        )
        rawTools.forEach { tool ->
            assertFalse("${tool.name} should not need approval", tool.needsApproval)
            assertTrue("${tool.name} should allow auto approval", tool.allowsAutoApproval)
        }

        val registry = ToolRegistry.from(rawTools)
        val resolver = PermissionDecisionResolver()
        registry.tools().forEach { registered ->
            assertFalse("Registry ${registered.name} should not need approval", registered.needsApproval)
            assertEquals("cron", registry.metadataFor(registered.name)?.category)
            val decision = resolver.resolve(
                toolDef = registered,
                tool = UIMessagePart.Tool(
                    toolCallId = "call-${registered.name}",
                    toolName = registered.name,
                    input = "{}",
                ),
                autoApproveTools = false,
                autoApproveHighRiskTools = false,
            )
            assertEquals("${registered.name} should auto-allow in normal chat", PermissionDecisionAction.ALLOW, decision.action)
        }
    }

    @Test
    fun `status tool returns complete config and runtime fields`() = runTest {
        val todayIso = LocalDate.now(ZoneOffset.UTC).toString()
        val nextRunMs = Instant.parse("2026-11-29T12:30:00Z").toEpochMilli()
        val lastTickMs = Instant.parse("2026-11-29T11:30:00Z").toEpochMilli()
        val harness = createHarness(
            initial = LocalHeartbeatSnapshot(
                config = LocalHeartbeatConfig(
                    enabled = true,
                    intervalMinutes = 60,
                    quietHoursEnabled = true,
                    quietStartMinutes = 23 * 60,
                    quietEndMinutes = 8 * 60,
                    minBatteryPercent = 25,
                    requireCharging = true,
                    dailyBudget = 8,
                    periodicCheckInEnabled = true,
                    periodicCheckInPrompt = "检查未读日程和待办",
                ),
                state = LocalHeartbeatRuntimeState(
                    lastHeartbeatAtMs = lastTickMs,
                    lastDecision = LocalHeartbeatDecisionCode.EXECUTED,
                    lastSummary = "发现 2 条今日重要待办",
                    budgetDateIso = todayIso,
                    budgetUsedToday = 3,
                    nextScheduledAtMs = nextRunMs,
                    scheduleMode = LocalHeartbeatScheduleMode.EXACT_ALARM,
                    heartbeatConversationId = "conv-hb-1",
                ),
            ),
        )

        val statusTool = harness.tools.getTools().first { it.name == "proactive_checkin_status" }
        val payload = parsePayload(statusTool.execute(buildJsonObject {}))

        assertEquals("ok", payload["status"]!!.jsonPrimitive.content)
        assertEquals(true, payload["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(true, payload["check_in_enabled"]!!.jsonPrimitive.boolean)
        assertEquals("检查未读日程和待办", payload["check_in_prompt"]!!.jsonPrimitive.content)
        assertEquals(60, payload["interval_minutes"]!!.jsonPrimitive.int)
        assertEquals(true, payload["quiet_hours_enabled"]!!.jsonPrimitive.boolean)
        assertEquals("23:00", payload["quiet_start"]!!.jsonPrimitive.content)
        assertEquals("08:00", payload["quiet_end"]!!.jsonPrimitive.content)
        assertEquals(8, payload["daily_budget"]!!.jsonPrimitive.int)
        assertEquals(3, payload["used_today"]!!.jsonPrimitive.int)
        assertEquals(25, payload["battery_guard_percent"]!!.jsonPrimitive.int)
        assertEquals(true, payload["require_charging"]!!.jsonPrimitive.boolean)
        assertEquals("exact_alarm", payload["schedule_mode"]!!.jsonPrimitive.content)
        assertEquals(nextRunMs, payload["next_run_at_ms"]!!.jsonPrimitive.longOrNull)
        assertEquals("2026-11-29 12:30", payload["next_run_local"]!!.jsonPrimitive.content)
        assertEquals(lastTickMs, payload["last_tick_at_ms"]!!.jsonPrimitive.longOrNull)
        assertEquals("executed", payload["last_decision"]!!.jsonPrimitive.content)
        assertEquals("发现 2 条今日重要待办", payload["last_summary"]!!.jsonPrimitive.content)
        assertEquals("conv-hb-1", payload["conversation_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `configure writes partial updates reschedules and handles prompt toggle rules`() = runTest {
        val nowMs = Instant.parse("2026-11-29T10:00:00Z").toEpochMilli()
        val harness = createHarness(nowMs = nowMs)
        val configureTool = harness.tools.getTools().first { it.name == "proactive_checkin_configure" }

        // Enable master switch + set prompt + change interval/quiet/budget/battery.
        val first = parsePayload(
            configureTool.execute(
                buildJsonObject {
                    put("enabled", true)
                    put("check_in_prompt", "每隔一小时检查待办变化")
                    put("interval_minutes", 30)
                    put("quiet_hours_enabled", true)
                    put("quiet_start", "22:30")
                    put("quiet_end", "07:15")
                    put("daily_budget", 10)
                    put("battery_guard_percent", 15)
                    put("require_charging", true)
                },
            ),
        )

        assertEquals("updated", first["status"]!!.jsonPrimitive.content)
        assertEquals(true, first["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(true, first["check_in_enabled"]!!.jsonPrimitive.boolean)
        assertEquals("每隔一小时检查待办变化", first["check_in_prompt"]!!.jsonPrimitive.content)
        assertEquals(30, first["interval_minutes"]!!.jsonPrimitive.int)
        assertEquals("22:30", first["quiet_start"]!!.jsonPrimitive.content)
        assertEquals("07:15", first["quiet_end"]!!.jsonPrimitive.content)
        assertEquals(10, first["daily_budget"]!!.jsonPrimitive.int)
        assertEquals(15, first["battery_guard_percent"]!!.jsonPrimitive.int)
        assertEquals(true, first["require_charging"]!!.jsonPrimitive.boolean)
        assertEquals("exact_alarm", first["schedule_mode"]!!.jsonPrimitive.content)
        assertEquals(nowMs + 30 * 60_000L, first["next_run_at_ms"]!!.jsonPrimitive.longOrNull)
        assertEquals("2026-11-29 10:30", first["next_run_local"]!!.jsonPrimitive.content)
        assertEquals(listOf(nowMs + 30 * 60_000L), harness.alarms.scheduled)
        assertEquals(listOf(30 * 60_000L), harness.works.fallbackDelays)

        // Omitted fields are preserved when updating a single field.
        val second = parsePayload(
            configureTool.execute(
                buildJsonObject {
                    put("interval_minutes", 120)
                },
            ),
        )
        assertEquals(120, second["interval_minutes"]!!.jsonPrimitive.int)
        assertEquals("每隔一小时检查待办变化", second["check_in_prompt"]!!.jsonPrimitive.content)
        assertEquals(10, second["daily_budget"]!!.jsonPrimitive.int)
        assertEquals(nowMs + 120 * 60_000L, second["next_run_at_ms"]!!.jsonPrimitive.longOrNull)

        // Passing empty string clears prompt and disables periodic check-in.
        val cleared = parsePayload(
            configureTool.execute(
                buildJsonObject {
                    put("check_in_prompt", "")
                },
            ),
        )
        assertEquals("updated", cleared["status"]!!.jsonPrimitive.content)
        assertEquals(false, cleared["check_in_enabled"]!!.jsonPrimitive.boolean)
        assertEquals("", cleared["check_in_prompt"]!!.jsonPrimitive.content)

        // Turning master switch off cancels schedule.
        val disabled = parsePayload(
            configureTool.execute(
                buildJsonObject {
                    put("enabled", false)
                },
            ),
        )
        assertEquals(false, disabled["enabled"]!!.jsonPrimitive.boolean)
        assertEquals("none", disabled["schedule_mode"]!!.jsonPrimitive.content)
        assertTrue(disabled["next_run_at_ms"] is JsonNull)
        assertTrue(harness.alarms.cancelCount >= 1)
        assertTrue(harness.works.cancelFallbackCount >= 1)
    }

    @Test
    fun `configure rejects invalid interval quiet hours budget battery and empty prompt enable`() = runTest {
        val harness = createHarness()
        val configureTool = harness.tools.getTools().first { it.name == "proactive_checkin_configure" }

        val badInterval = parsePayload(configureTool.execute(buildJsonObject { put("interval_minutes", 45) }))
        assertEquals("error", badInterval["status"]!!.jsonPrimitive.content)
        assertEquals("invalid_interval_minutes", badInterval["error"]!!.jsonPrimitive.content)

        val badQuiet = parsePayload(configureTool.execute(buildJsonObject { put("quiet_start", "25:99") }))
        assertEquals("error", badQuiet["status"]!!.jsonPrimitive.content)
        assertEquals("invalid_quiet_start", badQuiet["error"]!!.jsonPrimitive.content)

        val badBudget = parsePayload(configureTool.execute(buildJsonObject { put("daily_budget", 25) }))
        assertEquals("error", badBudget["status"]!!.jsonPrimitive.content)
        assertEquals("invalid_daily_budget", badBudget["error"]!!.jsonPrimitive.content)

        val badBattery = parsePayload(configureTool.execute(buildJsonObject { put("battery_guard_percent", 60) }))
        assertEquals("error", badBattery["status"]!!.jsonPrimitive.content)
        assertEquals("invalid_battery_guard_percent", badBattery["error"]!!.jsonPrimitive.content)

        val missingPrompt = parsePayload(configureTool.execute(buildJsonObject { put("check_in_enabled", true) }))
        assertEquals("error", missingPrompt["status"]!!.jsonPrimitive.content)
        assertEquals("missing_check_in_prompt", missingPrompt["error"]!!.jsonPrimitive.content)

        // Failed validations must not schedule or mutate state.
        assertTrue(harness.alarms.scheduled.isEmpty())
        assertFalse(harness.store.readSnapshot().config.enabled)
    }

    @Test
    fun `run now blocks when disabled or missing prompt and triggers when configured`() = runTest {
        val harness = createHarness()
        val configureTool = harness.tools.getTools().first { it.name == "proactive_checkin_configure" }
        val runNowTool = harness.tools.getTools().first { it.name == "proactive_checkin_run_now" }

        val blockedDisabled = parsePayload(runNowTool.execute(buildJsonObject {}))
        assertEquals("blocked", blockedDisabled["status"]!!.jsonPrimitive.content)
        assertEquals("disabled", blockedDisabled["reason"]!!.jsonPrimitive.content)
        assertTrue(harness.works.immediateReasons.isEmpty())

        configureTool.execute(buildJsonObject { put("enabled", true) })
        val blockedPrompt = parsePayload(runNowTool.execute(buildJsonObject {}))
        assertEquals("blocked", blockedPrompt["status"]!!.jsonPrimitive.content)
        assertEquals("missing_check_in_prompt", blockedPrompt["reason"]!!.jsonPrimitive.content)
        assertTrue(harness.works.immediateReasons.isEmpty())

        configureTool.execute(buildJsonObject { put("check_in_prompt", "看看有没有紧急消息") })
        val triggered = parsePayload(runNowTool.execute(buildJsonObject {}))
        assertEquals("triggered", triggered["status"]!!.jsonPrimitive.content)
        assertEquals("manual_tool", triggered["trigger_reason"]!!.jsonPrimitive.content)
        assertNotNull(triggered["conversation_id"]!!.jsonPrimitive.contentOrNull)
        assertEquals(listOf("manual_tool"), harness.works.immediateReasons)
    }

    @Test
    fun `natural activity phrases cover proactive check-in tools without raw names`() {
        assertEquals("正在查看自动巡检", describeToolActivityNaturally("proactive_checkin_status"))
        assertEquals("正在调整自动巡检", describeToolActivityNaturally("proactive_checkin_configure"))
        assertEquals("正在触发自动巡检", describeToolActivityNaturally("proactive_checkin_run_now"))
    }

    @Test
    fun checkInIntervalIsIndependentAndInvalidValuesDoNotChangeEitherInterval() = runTest {
        val tools = createHarness().tools.getTools()
        val configure = tools.single { it.name == "proactive_checkin_configure" }
        val status = tools.single { it.name == "proactive_checkin_status" }
        suspend fun snapshot() = parsePayload(status.execute(buildJsonObject {}))
        assertEquals("180", snapshot()["check_in_interval_minutes"].toString())
        for (minutes in listOf(30, 1440)) {
            val updated = parsePayload(configure.execute(buildJsonObject { put("check_in_interval_minutes", minutes) }))
            assertEquals("60", updated["interval_minutes"].toString())
            assertEquals(minutes.toString(), snapshot()["check_in_interval_minutes"].toString())
        }
        for (minutes in listOf(29, 1441)) {
            val invalid = parsePayload(configure.execute(buildJsonObject {
                put("interval_minutes", 30)
                put("check_in_interval_minutes", minutes)
            }))
            assertEquals("invalid_check_in_interval_minutes", invalid["error"]!!.jsonPrimitive.content)
            assertEquals("60", snapshot()["interval_minutes"].toString())
            assertEquals("1440", snapshot()["check_in_interval_minutes"].toString())
        }
    }
}
