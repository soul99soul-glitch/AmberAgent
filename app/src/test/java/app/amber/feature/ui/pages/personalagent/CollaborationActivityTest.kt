package app.amber.feature.ui.pages.personalagent

import app.amber.feature.macgateway.CenterBranch
import app.amber.feature.macgateway.CenterEntry
import app.amber.feature.macgateway.CollabOrigin
import app.amber.feature.ui.pages.personalagent.CollabProgressStepState.*
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class CollaborationActivityTest {
    private val done = CenterEntry("cloud", "task", "local-id", "peer-id", CollabOrigin("local-id", "chat"),
        "d", 1, "raw", "acked", "completed", 100, true, buckets = listOf("inbox", "sent"), participantId = "local-id")

    @Test fun onlyDeliveredSilentResultsShowDotsAndActionableTasksCountOnce() {
        val silent = done.copy(deliveryMode = "silent")
        val running = silent.copy(state = "waiting", phase = "running")
        val issues = listOf(running, done.copy(phase = "waiting_approval"), done.copy(phase = "failed"),
            done.copy(summaryFailed = true), done.copy(aliasConflict = true), done.copy(missingAttachment = true))
        assertTrue(issues.all { ActivityFilter.ACTIVE.includes(it) && it.needsAttention })
        assertFalse(ActivityFilter.SILENT.includes(running))
        assertTrue(ActivityFilter.SILENT.showsUnread(silent))
        assertFalse(ActivityFilter.ACTIVE.showsUnread(running))
        assertFalse(ActivityFilter.ALL.showsUnread(silent))
        val history = listOf(done, done.copy(deliveryMode = "summary"), done.copy(state = "orphaned"),
            running.copy(phase = "cancelled"), silent.copy(archivedAtMs = 120), silent.copy(unread = false))
        assertTrue(history.all { ActivityFilter.ALL.includes(it) && !it.needsAttention })
    }

    @Test fun attentionIsParticipantScopedAndMergesOnlyWithCountedTasksInTheSameRealm() {
        val silent = done.copy(deliveryMode = "silent")
        val executor = silent.copy(participantId = "peer-id")
        assertFalse(ActivityFilter.SILENT.includes(executor))
        assertFalse(ActivityFilter.SILENT.showsUnread(executor))
        assertTrue(ActivityFilter.ALL.includes(executor))
        val failed = done.copy(taskId = "failed", deliveryMode = "summary", summaryFailed = true, retryable = true)
        assertEquals("汇总失败，可重试", failed.statusText())
        assertEquals("汇总失败", failed.copy(participantId = "peer-id", retryable = false).statusText())
        val running = done.copy(taskId = "call", state = "waiting", phase = "running",
            branches = listOf(CenterBranch(workItemId = "work")))
        val rows = listOf(running, failed, silent, executor, done.copy(taskId = "normal"))
        assertEquals(2, ActivityFilter.ACTIVE.attentionCount(rows))
        assertEquals(1, ActivityFilter.SILENT.attentionCount(rows))
        assertEquals(0, ActivityFilter.ALL.attentionCount(rows))
        fun count(id: String, active: Boolean = true) = computeTaskInboxBadgeCountFromKeys(
            TaskBadgeTodoMask(emptySet(), emptySet()),
            listOf(TaskBadgeSessionKey(id, "处理会议纪要", active, null, false, false)),
            emptyList(), emptyList(), emptyList(), rows)
        assertEquals(3, count("work"))
        assertEquals(3, count("call"))
        assertEquals(3, count("task", active = false))
        assertEquals(4, count("unrelated"))
    }

    @Test fun titlesPreferRequestsAndNeverUseRoutingIdsAsFallback() {
        val branch = CenterBranch(request = JsonPrimitive("本地请求"), result = buildJsonObject { put("text", "已找到。详情如下") })
        val item = done.copy(branches = listOf(branch), resultPreview = "云端结果")
        assertEquals("请求摘要", item.copy(requestPreview = "请求摘要").activityTitle("角色"))
        assertEquals("本地请求", item.activityTitle("角色"))
        assertEquals("已找到", done.copy(branches = listOf(branch.copy(request = null))).activityTitle("角色"))
        assertEquals("云端处理", done.copy(executor = "cloud").roleText("local-id", emptyMap()))
        assertEquals("其他设备处理", done.roleText("local-id", mapOf("peer-id" to "peer-id")))
        assertEquals("跨端任务", done.copy(owner = "peer-id").roleText("peer-id", emptyMap()))
        assertEquals("帮小米 18 处理", done.roleText("peer-id", mapOf("local-id" to "小米 18")))
        assertEquals("帮 iPhone 18 Pro 处理", done.roleText("peer-id", mapOf("local-id" to "iPhone 18 Pro")))
        assertEquals("办公 iMac 处理", done.roleText("local-id", mapOf("peer-id" to "办公 iMac")))
        val progress = branch.copy(approvalStatus = "approved", timeline = listOf(buildJsonObject { put("phase", "running") }))
        assertEquals(listOf("执行中", "审批通过", "已完成"), progress.progressText(done))
    }

    private val progress = CenterBranch(timeline = listOf("queued", "running", "executing").map {
        buildJsonObject { put("phase", it) }
    })

    @Test fun completedProgressChecksEveryStepAndKeepsTheOriginalLabels() {
        val branch = progress.copy(approvalStatus = "approved")
        val labels = listOf("等待接手", "执行中", "审批通过", "已完成")
        assertEquals(labels, branch.progressText(done))
        assertEquals(labels.map { CollabProgressStep(it, DONE) }, branch.progressSteps(done))
    }

    @Test fun adjacentDuplicateLabelsKeepTheActiveTailUntilDeliveryFinishes() {
        val running = done.copy(state = "waiting", phase = "running")
        assertEquals(listOf(CollabProgressStep("等待接手", DONE), CollabProgressStep("执行中", ACTIVE)),
            progress.progressSteps(running))
        assertEquals(CollabProgressStep("正在交付", ACTIVE), progress.progressSteps(done.copy(state = "ready")).last())
    }

    @Test fun approvalAndTerminalFailuresKeepEarlierStepsChecked() {
        fun states(entry: CenterEntry) = progress.progressSteps(entry).map { it.state }
        assertEquals(listOf(DONE, DONE, WAITING_APPROVAL), states(done.copy(phase = "waiting_approval")))
        assertEquals(listOf(DONE, DONE, WAITING_APPROVAL), states(done.copy(phase = "running", approvalStatus = "pending")))
        assertEquals(listOf(DONE, DONE, FAILED), states(done.copy(phase = "failed")))
        assertEquals(listOf(DONE, DONE, FAILED), states(done.copy(summaryFailed = true, retryable = true)))
        assertEquals(listOf(DONE, DONE, CANCELLED), states(done.copy(phase = "cancelled")))
        for (approval in listOf("rejected", "denied", "expired")) {
            assertEquals(listOf(DONE, DONE, FAILED, FAILED), states(done.copy(phase = "failed", approvalStatus = approval)))
        }
    }

    @Test fun staticLabelsUseLocalMidnightForGroups() {
        fun ms(time: String) = Instant.parse("2026-12-" + time + "Z").toEpochMilli()
        val time = ActivityTime(ms("27T17:05:00"), ZoneId.of("Asia/Shanghai"))
        assertEquals("刚刚", time.label(ms("27T17:04:59")))
        assertEquals("5分钟前", time.label(ms("27T17:00:00")))
        assertEquals("00:00", time.label(ms("27T16:00:00")))
        assertEquals("今天", time.group(ms("27T16:00:00")))
        assertEquals("昨天", time.label(ms("27T15:59:59")))
        assertEquals("更早", time.group(ms("26T12:00:00")))
        assertEquals("12-26", time.label(ms("26T12:00:00")))
        val midnight = ActivityTime(ms("27T15:59:59"), ZoneId.of("Asia/Shanghai"))
        val ahead = ms("27T16:00:01")
        assertEquals("今天", midnight.group(ahead))
        assertEquals("刚刚", midnight.label(ahead))
        val groups = midnight.groups(listOf("25T10:00:00", "26T10:00:00", "27T16:00:01").map {
            done.copy(createdAtMs = ms(it))
        })
        assertEquals(listOf("今天", "昨天", "更早"), groups.keys.toList())
    }
}
