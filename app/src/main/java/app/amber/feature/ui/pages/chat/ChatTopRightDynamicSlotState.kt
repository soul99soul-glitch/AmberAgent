package app.amber.feature.ui.pages.chat

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.runtime.Immutable
import app.amber.feature.macgateway.CrossDeviceApprovalEntry
import app.amber.feature.macgateway.CrossDeviceTask
import app.amber.feature.macgateway.CrossDeviceContinuityContract
import app.amber.feature.macgateway.CrossDeviceHandoffEntry
import app.amber.feature.macgateway.CrossDeviceWave2Contract
import app.amber.feature.macgateway.DeviceSessionCheckpoint
import app.amber.feature.macgateway.ProactiveWhisperEvent
import app.amber.feature.macgateway.RelayItemMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

enum class TopRightSlotPriority {
    L1_DEVICE_TASK,
    L1_APPROVAL,
    L1_EMERGENCY_STOP,
    L1_RETRY,
    L2_CONTINUITY,
    L2_RETURN_DEW,
    L2_WHISPER,
    L3_OFFSCREEN_ARTIFACT,
}

enum class TopRightSlotTone {
    ACCENT,
    DANGER_RED,
    WARNING_ORANGE,
    MONOCHROME,
}

@Immutable
sealed class ReturnDewPayload {
    abstract val key: String
    abstract val capturedAtMs: Long

    @Immutable
    data class ClipboardText(
        val text: String,
        val isUrl: Boolean,
        override val capturedAtMs: Long,
    ) : ReturnDewPayload() {
        override val key: String = "dew:clip:${text.hashCode()}:$capturedAtMs"
    }

    @Immutable
    data class RecentScreenshot(
        val uri: Uri,
        val displayName: String,
        override val capturedAtMs: Long,
    ) : ReturnDewPayload() {
        override val key: String = "dew:shot:$uri:$capturedAtMs"
    }
}

@Immutable
sealed class ContinuityCandidate {
    abstract val key: String
    abstract val sourceDeviceId: String
    abstract val sourceLabel: String
    abstract val title: String
    abstract val summary: String
    abstract val remoteRunning: Boolean

    @Immutable
    data class Handoff(
        val entry: CrossDeviceHandoffEntry,
    ) : ContinuityCandidate() {
        override val key: String = "handoff:${entry.item.id}"
        override val sourceDeviceId: String = entry.item.sourceDeviceId
        override val sourceLabel: String = entry.item.sourceLabel()
        override val title: String = entry.item.continuity?.topicTitle
            ?.takeIf { it.isNotBlank() }
            ?: entry.item.title?.takeIf { it.isNotBlank() }
            ?: "跨端接力"
        override val summary: String = entry.item.continuity?.whatJustHappened
            ?.takeIf { it.isNotBlank() }
            ?: entry.item.summary
        override val remoteRunning: Boolean =
            entry.item.continuity?.activeTaskStatus == CrossDeviceContinuityContract.TASK_STATUS_RUNNING
    }

    @Immutable
    data class Relay(
        val item: RelayItemMeta,
    ) : ContinuityCandidate() {
        override val key: String = "relay:${item.id}"
        override val sourceDeviceId: String = item.sourceDeviceId
        override val sourceLabel: String = item.sourceDeviceName.trim()
            .takeIf { it.isNotEmpty() }
            ?: CrossDeviceWave2Contract.formatPlatformLabel(item.sourcePlatform)
        override val title: String = item.filename?.takeIf { it.isNotBlank() } ?: "跨端文件"
        override val summary: String = item.textPreview?.takeIf { it.isNotBlank() }
            ?: "来自 $sourceLabel 的文件"
        override val remoteRunning: Boolean = false
    }

    @Immutable
    data class Checkpoint(
        val checkpoint: DeviceSessionCheckpoint,
    ) : ContinuityCandidate() {
        override val key: String = "checkpoint:${checkpoint.deviceId}:${checkpoint.updatedAtMs}"
        override val sourceDeviceId: String = checkpoint.deviceId
        override val sourceLabel: String = checkpoint.sourceLabel()
        override val title: String = checkpoint.continuity?.topicTitle
            ?.takeIf { it.isNotBlank() }
            ?: checkpoint.title?.takeIf { it.isNotBlank() }
            ?: "正在进行的对话"
        override val summary: String = checkpoint.continuity?.whatJustHappened
            ?.takeIf { it.isNotBlank() }
            ?: checkpoint.summary
        override val remoteRunning: Boolean =
            checkpoint.continuity?.activeTaskStatus == CrossDeviceContinuityContract.TASK_STATUS_RUNNING
    }
}

@Immutable
data class WhisperCandidate(
    val key: String,
    val title: String,
    val body: String,
    val actionLabel: String,
    val actionPrompt: String,
    val sourceLabel: String,
    val isVoiceCallSummary: Boolean = false,
)

/**
 * Single active state rendered in the chat top-right 40dp liquid glass dynamic slot.
 * [None] occupies 0dp completely empty.
 */
@Immutable
sealed class TopRightDynamicSlot {
    abstract val dismissKey: String?
    abstract val dismissible: Boolean

    @Immutable
    data object None : TopRightDynamicSlot() {
        override val dismissKey: String? = null
        override val dismissible: Boolean = false
    }

    @Immutable
    data class Active(
        val priority: TopRightSlotPriority,
        val tone: TopRightSlotTone,
        val contentDescription: String,
        val showBreathingRing: Boolean = false,
        val showRemoteProgressRing: Boolean = false,
        val artifactKind: ShelfItemKind? = null,
        val isScreenshotDew: Boolean = false,
        val continuity: ContinuityCandidate? = null,
        val returnDew: ReturnDewPayload? = null,
        val whisper: WhisperCandidate? = null,
        val offscreenArtifact: ShelfItem? = null,
        val deviceTask: CrossDeviceTask? = null,
        val approvalEntry: CrossDeviceApprovalEntry? = null,
        override val dismissKey: String? = null,
        override val dismissible: Boolean = true,
    ) : TopRightDynamicSlot()
}

/**
 * Inputs for the single dynamic slot.
 */
data class TopRightSlotInputs(
    val deviceTask: CrossDeviceTask? = null,
    val hasPendingCrossDeviceApproval: Boolean = false,
    val primaryCrossDeviceApproval: CrossDeviceApprovalEntry? = null,
    val hasPendingLocalApproval: Boolean = false,
    val hasActiveVirtualScreenOrControl: Boolean = false,
    val hasActiveRemoteControl: Boolean = false,
    val hasRecoverableFailure: Boolean = false,
    val recoverableFailureId: String? = null,
    val isGenerating: Boolean = false,
    val incomingHandoffs: List<CrossDeviceHandoffEntry> = emptyList(),
    val incomingRelays: List<RelayItemMeta> = emptyList(),
    val remoteCheckpoints: List<DeviceSessionCheckpoint> = emptyList(),
    val remoteTaskRunning: Boolean = false,
    val returnDew: ReturnDewPayload? = null,
    val userStartedTypingSinceDew: Boolean = false,
    val proactiveWhisper: ProactiveWhisperEvent? = null,
    val backgroundWakeupTitle: String? = null,
    val backgroundWakeupBody: String? = null,
    val recentVoiceCallDurationSec: Int? = null,
    val offscreenHighValueArtifact: ShelfItem? = null,
    val dismissedKeys: Set<String> = emptySet(),
    val nowMs: Long = System.currentTimeMillis(),
)

/**
 * A live cross-device task owns the slot except during virtual screen takeover.
 *
 * Priority:
 * 1. L1 Approval (accent + slow breathing ring)
 * 2. L1 Emergency Stop (red)
 * 3. L1 Recoverable Failure Retry (warm orange)
 * 4. L2 Cross-device Continuity (handoff / relay / fresh <= 3m checkpoint; optional 1.5dp progress ring)
 * 5. L2 15-20s Return Dew (recent screenshot or high-intent clipboard text/link; retracts on timeout or typing)
 * 6. L2 Amber Whisper (proactive.whisper / background wakeup / >20s voice call hangup)
 * 7. L3 Offscreen High-Value Artifact
 * 8. Idle -> [TopRightDynamicSlot.None] (0dp empty)
 */
object ChatTopRightDynamicSlotResolver {
    const val RETURN_DEW_TTL_MS = 18_000L
    const val VOICE_CALL_SUMMARY_MIN_SEC = 20

    val HIGH_VALUE_ARTIFACT_KINDS: Set<ShelfItemKind> = setOf(
        ShelfItemKind.MINI_APP,
        ShelfItemKind.HTML,
        ShelfItemKind.IMAGE,
        ShelfItemKind.VIDEO,
        ShelfItemKind.FILE,
    )

    fun resolve(inputs: TopRightSlotInputs): TopRightDynamicSlot {
        val task = inputs.deviceTask
        if (task != null && !task.settled && !inputs.hasActiveVirtualScreenOrControl) {
            return TopRightDynamicSlot.Active(
                priority = TopRightSlotPriority.L1_DEVICE_TASK,
                tone = if (task.waiting) TopRightSlotTone.WARNING_ORANGE else TopRightSlotTone.ACCENT,
                contentDescription = task.line,
                deviceTask = task,
                dismissKey = task.signalId,
                dismissible = false,
            )
        }
        // 1. L1 Approval (theme accent + restrained slow breathing ring)
        if (inputs.hasPendingCrossDeviceApproval || inputs.hasPendingLocalApproval) {
            return TopRightDynamicSlot.Active(
                priority = TopRightSlotPriority.L1_APPROVAL,
                tone = TopRightSlotTone.ACCENT,
                contentDescription = "待确认审批",
                showBreathingRing = true,
                approvalEntry = inputs.primaryCrossDeviceApproval,
                dismissKey = null,
                dismissible = false,
            )
        }

        // 2. L1 Emergency Stop (red)
        if (inputs.hasActiveVirtualScreenOrControl || inputs.hasActiveRemoteControl) {
            return TopRightDynamicSlot.Active(
                priority = TopRightSlotPriority.L1_EMERGENCY_STOP,
                tone = TopRightSlotTone.DANGER_RED,
                contentDescription = if (inputs.hasActiveVirtualScreenOrControl) "紧急停止操控" else "停止等待远程任务",
                dismissKey = null,
                dismissible = false,
            )
        }

        // 3. L1 Recoverable Failure Retry (warm orange)
        if (inputs.hasRecoverableFailure && !inputs.isGenerating) {
            val retryKey = inputs.recoverableFailureId?.let { "l1:retry:$it" } ?: "l1:retry"
            if (retryKey !in inputs.dismissedKeys) {
                return TopRightDynamicSlot.Active(
                    priority = TopRightSlotPriority.L1_RETRY,
                    tone = TopRightSlotTone.WARNING_ORANGE,
                    contentDescription = "重试失败请求",
                    dismissKey = retryKey,
                    dismissible = true,
                )
            }
        }

        // 4. L2 Cross-device Continuity (handoff.created / relay.created / fresh <= 3m checkpoint)
        val continuityCandidate = pickContinuityCandidate(inputs)
        if (continuityCandidate != null) {
            return TopRightDynamicSlot.Active(
                priority = TopRightSlotPriority.L2_CONTINUITY,
                tone = TopRightSlotTone.ACCENT,
                contentDescription = "跨端接力",
                showRemoteProgressRing = continuityCandidate.remoteRunning || inputs.remoteTaskRunning,
                continuity = continuityCandidate,
                dismissKey = continuityCandidate.key,
                dismissible = true,
            )
        }

        // 5. L2 15-20s Return Dew (auto-retracts on timeout or when user starts typing)
        val dew = inputs.returnDew
        if (dew != null &&
            !inputs.userStartedTypingSinceDew &&
            dew.key !in inputs.dismissedKeys &&
            (inputs.nowMs - dew.capturedAtMs) in 0L..RETURN_DEW_TTL_MS
        ) {
            return TopRightDynamicSlot.Active(
                priority = TopRightSlotPriority.L2_RETURN_DEW,
                tone = TopRightSlotTone.ACCENT,
                contentDescription = if (dew is ReturnDewPayload.RecentScreenshot) "填入刚截的图" else "填入刚复制的内容",
                isScreenshotDew = dew is ReturnDewPayload.RecentScreenshot,
                returnDew = dew,
                dismissKey = dew.key,
                dismissible = true,
            )
        }

        // 6. L2 Amber Whisper (proactive.whisper / wakeup / >20s voice call hangup)
        val whisper = pickWhisperCandidate(inputs)
        if (whisper != null) {
            return TopRightDynamicSlot.Active(
                priority = TopRightSlotPriority.L2_WHISPER,
                tone = TopRightSlotTone.ACCENT,
                contentDescription = "Amber 悄悄话",
                whisper = whisper,
                dismissKey = whisper.key,
                dismissible = true,
            )
        }

        // 7. L3 Offscreen High-Value Artifact
        val artifact = inputs.offscreenHighValueArtifact
        if (artifact != null && artifact.kind in HIGH_VALUE_ARTIFACT_KINDS) {
            val artKey = "l3:artifact:${artifact.nodeId}:${artifact.target}"
            if (artKey !in inputs.dismissedKeys) {
                return TopRightDynamicSlot.Active(
                    priority = TopRightSlotPriority.L3_OFFSCREEN_ARTIFACT,
                    tone = TopRightSlotTone.MONOCHROME,
                    contentDescription = "回到成品",
                    artifactKind = artifact.kind,
                    offscreenArtifact = artifact,
                    dismissKey = artKey,
                    dismissible = true,
                )
            }
        }

        // 8. Idle -> 0dp empty
        return TopRightDynamicSlot.None
    }

    private fun pickContinuityCandidate(inputs: TopRightSlotInputs): ContinuityCandidate? {
        inputs.incomingHandoffs
            .asSequence()
            .filter { !it.item.isExpiredAt(inputs.nowMs) }
            .map { ContinuityCandidate.Handoff(it) }
            .firstOrNull { it.key !in inputs.dismissedKeys }
            ?.let { return it }

        inputs.incomingRelays
            .asSequence()
            .filterNot { it.isExpiredAt(inputs.nowMs) }
            .map { ContinuityCandidate.Relay(it) }
            .firstOrNull { it.key !in inputs.dismissedKeys }
            ?.let { return it }

        inputs.remoteCheckpoints
            .asSequence()
            .filter { it.isFreshAt(inputs.nowMs, CrossDeviceContinuityContract.FRESH_CHECKPOINT_WINDOW_MS) }
            .sortedByDescending { it.updatedAtMs }
            .map { ContinuityCandidate.Checkpoint(it) }
            .firstOrNull { it.key !in inputs.dismissedKeys }
            ?.let { return it }

        return null
    }

    private fun pickWhisperCandidate(inputs: TopRightSlotInputs): WhisperCandidate? {
        val proactive = inputs.proactiveWhisper
        if (proactive != null) {
            val key = "whisper:proactive:${proactive.id}"
            if (key !in inputs.dismissedKeys) {
                return WhisperCandidate(
                    key = key,
                    title = proactive.title,
                    body = proactive.body,
                    actionLabel = "展开聊聊",
                    actionPrompt = proactive.actionPrompt ?: "聊聊这个：${proactive.title}",
                    sourceLabel = proactive.sourceLabel,
                )
            }
        }

        val voiceSec = inputs.recentVoiceCallDurationSec
        if (voiceSec != null && voiceSec > VOICE_CALL_SUMMARY_MIN_SEC) {
            val key = "whisper:voice:$voiceSec"
            if (key !in inputs.dismissedKeys) {
                return WhisperCandidate(
                    key = key,
                    title = "刚结束 ${voiceSec} 秒语音通话",
                    body = "要把刚才通话里的要点和待办整理成一份清晰纪要吗？",
                    actionLabel = "整理纪要",
                    actionPrompt = "请帮我整理刚才那段语音通话的核心要点、结论和待办事项。",
                    sourceLabel = "语音通话",
                    isVoiceCallSummary = true,
                )
            }
        }

        val wakeBody = inputs.backgroundWakeupBody?.trim()?.takeIf { it.isNotEmpty() }
        if (wakeBody != null) {
            val wakeTitle = inputs.backgroundWakeupTitle?.trim()?.takeIf { it.isNotEmpty() } ?: "后台巡检有新发现"
            val key = "whisper:wakeup:${wakeTitle.hashCode()}:${wakeBody.hashCode()}"
            if (key !in inputs.dismissedKeys) {
                return WhisperCandidate(
                    key = key,
                    title = wakeTitle,
                    body = wakeBody,
                    actionLabel = "展开聊聊",
                    actionPrompt = "展开说说刚才这条提醒：$wakeTitle",
                    sourceLabel = "Amber",
                )
            }
        }

        return null
    }

    /**
     * Picks the newest high-value [ShelfItem] whose [ShelfItem.nodeId] is not currently visible in
     * the timeline viewport.
     */
    fun findOffscreenHighValueArtifact(
        shelfItems: List<ShelfItem>,
        visibleKeyStrings: Set<String>,
        hasMessages: Boolean,
    ): ShelfItem? {
        if (!hasMessages || shelfItems.isEmpty() || visibleKeyStrings.isEmpty()) return null
        return shelfItems.firstOrNull { item ->
            if (item.kind !in HIGH_VALUE_ARTIFACT_KINDS) return@firstOrNull false
            val idStr = item.nodeId.toString()
            visibleKeyStrings.none { visibleKey -> visibleKey == idStr || visibleKey.contains(idStr) }
        }
    }
}

/**
 * Pure intent classifier & foreground capture helper for L2 15-20s Return Dew.
 */
object ReturnDewDetector {
    private const val SCREENSHOT_FRESHNESS_MS = 30_000L
    private const val MAX_HIGH_INTENT_CLIPBOARD_CHARS = 600

    fun isHighIntentClipboardText(raw: String?): Boolean {
        val text = raw?.trim() ?: return false
        if (text.length < 4 || text.length > MAX_HIGH_INTENT_CLIPBOARD_CHARS) return false
        if (isUrl(text)) return true
        // Multi-word sentence, question, code snippet, stack trace, or structured note
        val hasIntentSignals = text.contains("http://", ignoreCase = true) ||
            text.contains("https://", ignoreCase = true) ||
            text.contains('\n') ||
            text.contains('?') || text.contains('？') ||
            text.contains(':') || text.contains('：') ||
            text.length >= 16
        return hasIntentSignals
    }

    fun isUrl(raw: String): Boolean {
        val trimmed = raw.trim().lowercase()
        return (trimmed.startsWith("https://") || trimmed.startsWith("http://")) &&
            !trimmed.contains(' ') && trimmed.length >= 10
    }

    suspend fun captureOnForegroundResume(
        context: Context,
        lastSeenClipboardHash: Int?,
        lastSeenScreenshotUri: String?,
        currentComposerText: String,
        nowMs: Long = System.currentTimeMillis(),
    ): ReturnDewPayload? {
        // 1. Check recent screenshot (within 30s) safely without requesting extra permissions.
        val screenshot = withContext(Dispatchers.IO) {
            queryRecentScreenshot(context, nowMs)
        }
        if (screenshot != null && screenshot.uri.toString() != lastSeenScreenshotUri) {
            return screenshot
        }

        // 2. Check clipboard for high-intent text/URL (main thread safe).
        val clipText = runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
        }.getOrNull()
        if (clipText != null &&
            isHighIntentClipboardText(clipText) &&
            clipText.hashCode() != lastSeenClipboardHash &&
            !currentComposerText.contains(clipText)
        ) {
            return ReturnDewPayload.ClipboardText(
                text = clipText,
                isUrl = isUrl(clipText),
                capturedAtMs = nowMs,
            )
        }
        return null
    }

    private fun queryRecentScreenshot(context: Context, nowMs: Long): ReturnDewPayload.RecentScreenshot? =
        runCatching {
            val thresholdSec = (nowMs - SCREENSHOT_FRESHNESS_MS) / 1_000L
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.RELATIVE_PATH,
            )
            val selection = "${MediaStore.Images.Media.DATE_ADDED} >= ?"
            val args = arrayOf(thresholdSec.toString())
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                sortOrder,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val pathIdx = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                    val path = if (pathIdx >= 0) cursor.getString(pathIdx).orEmpty() else ""
                    val looksLikeScreenshot = name.contains("screenshot", ignoreCase = true) ||
                        path.contains("screenshot", ignoreCase = true) ||
                        name.contains("截屏") || path.contains("截屏")
                    if (!looksLikeScreenshot) continue
                    val id = cursor.getLong(idIdx)
                    val uri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                    return@runCatching ReturnDewPayload.RecentScreenshot(
                        uri = uri,
                        displayName = name.ifBlank { "截屏图片" },
                        capturedAtMs = nowMs,
                    )
                }
                null
            }
        }.getOrNull()
}
