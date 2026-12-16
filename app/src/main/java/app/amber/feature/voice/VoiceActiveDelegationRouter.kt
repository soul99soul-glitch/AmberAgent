package app.amber.feature.voice

import java.util.Locale

enum class ActiveDelegationIntent {
    CANCEL,
    STEER,
    CHITCHAT,
}

/**
 * Classifies an incoming spoken/delegated utterance while a background main-brain or
 * virtual-screen delegation is already running:
 * - [CANCEL]: explicitly stop the active task
 * - [STEER]: mid-flight course correction or follow-up injected into the running task
 * - [CHITCHAT]: side conversation that must NOT interrupt or cancel the background task
 */
object VoiceActiveDelegationRouter {
    private val explicitCancelPhrases = listOf(
        "别干了", "别做了", "别弄了", "算了别做了", "算了别弄了", "停下来", "停止任务", "取消任务", "取消这个任务",
        "算了别弄", "算了别做", "不用做了", "不用弄了", "先停下", "先别做了", "中止任务",
        "终止任务", "撤回任务", "取消刚才的", "取消刚才的任务", "停止当前任务", "取消当前任务",
        "停掉后台", "stop the task", "cancel the task",
        "abort task", "cancel it", "stop running",
    ).mapTo(hashSetOf(), ::normalize)

    private val exactCancelWords = setOf(
        "取消", "停止", "算了", "别弄了", "别做了", "停下", "打住",
        "cancel", "stop", "abort", "never mind",
    ).mapTo(hashSetOf(), ::normalize)

    private val steerMarkers = listOf(
        "改成", "换成", "改用", "换个", "顺便", "别忘了", "别忘", "加上", "再加",
        "只要", "不要", "别选", "优先", "重点", "过滤", "筛选", "发到对话", "发对话",
        "存相册", "保存到相册", "截图", "重新", "改一下", "调整", "补充", "追加",
        "另外帮我", "还有帮我", "排除", "限制", "改为", "请把",
        "instead", "change to", "switch to", "also add", "make sure", "only ", "don't include",
    ).mapTo(hashSetOf(), ::normalize)

    fun classify(
        utterance: String,
        hasActiveDelegation: Boolean,
    ): ActiveDelegationIntent {
        val raw = utterance.trim()
        if (raw.isEmpty()) return ActiveDelegationIntent.CHITCHAT
        val normalized = normalize(raw)
        if (normalized.isEmpty()) return ActiveDelegationIntent.CHITCHAT

        if (!hasActiveDelegation) {
            return ActiveDelegationIntent.STEER
        }

        val cancelDirective = normalized.removePrefix("请").removePrefix("帮我").removeSuffix("吧")
        if (raw.none { it == '?' || it == '？' } &&
            (cancelDirective in exactCancelWords || cancelDirective in explicitCancelPhrases)
        ) {
            return ActiveDelegationIntent.CANCEL
        }

        if (VoiceBargeInPolicy.isLightweightBackchannel(raw)) {
            return ActiveDelegationIntent.CHITCHAT
        }

        return if (steerMarkers.any { it in normalized }) {
            ActiveDelegationIntent.STEER
        } else {
            ActiveDelegationIntent.CHITCHAT
        }
    }

    private fun normalize(raw: String): String = raw
        .trim()
        .replace(Regex("[\\s，。！？、；：,.!?;:\"'“”‘’（）()【】\\[\\]]+"), "")
        .lowercase(Locale.ROOT)
}

/**
 * Throttles and deduplicates background task/virtual-screen status milestones before gently
 * announcing them to the live voice channel (>= 6s minimum gap, skips noisy boilerplate).
 */
class VoiceMilestoneThrottler(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var lastAnnouncementMs: Long = Long.MIN_VALUE
    private val announcedMilestones = mutableSetOf<String>()

    fun reset() {
        lastAnnouncementMs = Long.MIN_VALUE
        announcedMilestones.clear()
    }

    fun offer(rawStatus: String?, isUserOrAssistantBusySpeaking: Boolean = false): String? {
        if (isUserOrAssistantBusySpeaking) return null
        val cleaned = VoiceDualTrackFormatter.formatForSpeech(
            rawStatus.orEmpty(), maxChars = 60, speakFullProse = false,
        ).spokenText
        if (cleaned.length < 3) return null
        if (isNoisyBoilerplate(cleaned)) return null

        val normalized = cleaned.lowercase(Locale.ROOT)
        if (normalized in announcedMilestones) return null

        val now = clock()
        if (lastAnnouncementMs != Long.MIN_VALUE && now - lastAnnouncementMs < minIntervalMs) {
            return null
        }

        lastAnnouncementMs = now
        announcedMilestones.add(normalized)
        return cleaned
    }

    private fun isNoisyBoilerplate(status: String): Boolean {
        val lowered = status.lowercase(Locale.ROOT)
        return lowered in IGNORED_STATUSES ||
            lowered.startsWith("正在由 amber 主脑处理") ||
            lowered.startsWith("正在思考") ||
            lowered.startsWith("思考了") ||
            lowered.startsWith("正在整理回复") ||
            lowered.startsWith("正在调用") ||
            lowered.startsWith("调用工具") ||
            lowered.startsWith("执行工具") ||
            lowered.startsWith("等待工具审批") ||
            lowered.startsWith("准备回复") ||
            lowered.startsWith("思考中") ||
            RAW_TOOL_IDENTIFIER_REGEX.containsMatchIn(lowered)
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MS: Long = 6_000L

        private val RAW_TOOL_IDENTIFIER_REGEX = Regex("\\b(?:mcp__[a-z0-9_]+|[a-z]+_[a-z0-9_]+)\\b")

        private val IGNORED_STATUSES = setOf(
            "处理中", "处理中…", "处理中...", "执行中", "执行中…", "执行中...",
            "加载中", "加载中…", "等待中", "思考中", "正在处理", "正在处理…",
            "正在整理回复", "正在整理回复…",
            "thinking", "processing", "working",
        )
    }
}
