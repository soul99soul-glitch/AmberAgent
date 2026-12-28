package app.amber.feature.ui.pages.personalagent

import app.amber.feature.macgateway.CenterBranch
import app.amber.feature.macgateway.CenterEntry
import app.amber.feature.macgateway.field
import app.amber.feature.macgateway.prose
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class ActivityFilter(val label: String) {
    ACTIVE("进行中 / 待处理"), SILENT("静默与来信"), ALL("全部记录");

    fun includes(entry: CenterEntry) = when (this) {
        ACTIVE -> entry.needsAction
        SILENT -> entry.silentDelivery
        ALL -> true
    }

    fun attentionCount(rows: List<CenterEntry>) = when (this) {
        ACTIVE -> rows.count { it.needsAction }
        SILENT -> rows.count(::showsUnread)
        ALL -> 0
    }

    fun showsUnread(entry: CenterEntry) = this == SILENT && entry.silentDelivery && entry.unread
}

internal fun CenterEntry.roleText(device: String, names: Map<String, String>): String {
    if (owner == executor || device != owner && device != executor) return "跨端任务"
    val peer = if (device == owner) executor else owner
    val name = if (peer == "cloud") "云端" else names[peer]?.trim()
        ?.takeUnless { it.isBlank() || it == peer || it == device || it == "本机" } ?: "其他设备"
    val action = if (name.last().code < 128) "$name 处理" else "${name}处理"
    return when {
        device == owner -> action
        name.first().code < 128 -> "帮 $action"
        else -> "帮$action"
    }
}

internal fun CenterEntry.activityTitle(role: String): String {
    val request = requestPreview?.takeIf { it.isNotBlank() }
        ?: branches.firstNotNullOfOrNull { it.prompt?.takeIf(String::isNotBlank) }
    if (request != null) return request.trim()
    val result = resultPreview?.takeIf { it.isNotBlank() }
        ?: branches.firstNotNullOfOrNull { it.text?.takeIf(String::isNotBlank) }
    return result?.trim()?.substringBefore('\n')?.takeWhile { it !in "。！？!?" }
        ?.takeIf { it.isNotBlank() } ?: role
}

internal fun CenterEntry.statusText() = when {
    aliasConflict -> "来源待核对"
    missingAttachment -> "等待补齐附件"
    canRetrySummary -> "汇总失败，可重试"
    summaryFailed -> "汇总失败"
    phase == "failed" -> if (retryable) "待重试" else "执行失败"
    phase == "waiting_approval" || approvalStatus == "pending" -> "等待审批"
    phase == "cancelled" -> "已取消"
    state == "orphaned" -> "仅供查阅"
    state in setOf("claimed", "prepared", "ready") -> "正在交付"
    else -> phaseText(phase) ?: "执行中"
}

internal fun CenterBranch.progressText(entry: CenterEntry): List<String> = buildList {
    for (step in timeline) {
        val text = step.prose() ?: continue
        val label = if (text == step.field("phase")) phaseText(text) ?: continue else text
        if (lastOrNull() != label) add(label)
    }
    val approval = when (approvalStatus ?: entry.approvalStatus) {
        "approved" -> "审批通过"
        "rejected", "denied" -> "审批已拒绝"
        "answered" -> "已答复"
        "expired" -> "审批已过期"
        "pending" -> "等待审批"
        else -> null
    }
    if (approval != null && lastOrNull() != approval) add(approval)
    val status = entry.statusText()
    if (lastOrNull() != status) add(status)
}

private fun phaseText(phase: String?) = when (phase) {
    "queued" -> "等待接手"
    "running", "executing" -> "执行中"
    "waiting_approval" -> "等待审批"
    "completed" -> "已完成"
    "cancelled" -> "已取消"
    "failed" -> "执行失败"
    else -> null
}

// Freeze the clock for a list snapshot. Calendar days, not 24-hour intervals, define yesterday.
internal class ActivityTime(private val now: Long, private val zone: ZoneId = ZoneId.systemDefault()) {
    private val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    private val clock = DateTimeFormatter.ofPattern("HH:mm")
    private val date = DateTimeFormatter.ofPattern("MM-dd")

    fun group(ms: Long): String {
        val day = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        return when {
            day >= today -> "今天"
            day == today.minusDays(1) -> "昨天"
            else -> "更早"
        }
    }

    fun groups(entries: List<CenterEntry>): Map<String, List<CenterEntry>> {
        val byDay = entries.groupBy { group(it.activityAtMs) }
        return buildMap {
            for (day in listOf("今天", "昨天", "更早")) byDay[day]?.let { put(day, it) }
        }
    }

    fun label(ms: Long): String {
        if (ms <= 0) return ""
        val instant = Instant.ofEpochMilli(ms).atZone(zone)
        val minutes = (now - ms) / 60_000
        return when (group(ms)) {
            "昨天" -> "昨天"
            "今天" -> when {
                minutes <= 0 -> "刚刚"
                minutes < 60 -> "${minutes}分钟前"
                else -> clock.format(instant)
            }
            else -> date.format(instant)
        }
    }
}
