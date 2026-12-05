package app.amber.feature.ui.pages.chat

import app.amber.feature.macgateway.ConversationHandoffItem
import app.amber.feature.macgateway.CrossDeviceApprovalEntry
import app.amber.feature.macgateway.CrossDeviceContinuityContract
import app.amber.feature.macgateway.CrossDeviceHandoffEntry
import app.amber.feature.macgateway.DeviceSessionCheckpoint
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.macgateway.HandoffContinuityPacket
import app.amber.feature.macgateway.PendingApprovalItem
import app.amber.feature.macgateway.ProactiveWhisperEvent
import app.amber.feature.macgateway.RelayItemMeta
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Targeted JVM unit tests for the top-right 40dp unified liquid glass dynamic slot:
 * - Idle returns `TopRightDynamicSlot.None` (0dp empty)
 * - Strict 7-state pure-boolean priority (L1 Approval > L1 EmergencyStop > L1 Retry
 *   > L2 Continuity > L2 15-20s Return Dew > L2 Amber Whisper > L3 Offscreen High-Value Artifact)
 * - Breathing ring strictly restricted to L1 Approval; remote progress ring on running continuity
 * - Return Dew 18s expiry & immediate retract on user typing + high-intent clipboard classifier
 * - Offscreen high-value artifact detection & dismiss behavior
 */
class ChatTopRightDynamicSlotTest {

    private val now = 1_796_400_100_000L

    private fun sampleApproval(): CrossDeviceApprovalEntry = CrossDeviceApprovalEntry(
        slotRole = GatewayEndpointRole.CLOUD,
        gatewayName = "Cloud",
        item = PendingApprovalItem(id = "apr-1", toolName = "shell", detail = "run build"),
        connectionGeneration = 1L,
    )

    private fun sampleHandoff(): CrossDeviceHandoffEntry = CrossDeviceHandoffEntry(
        slotRole = GatewayEndpointRole.CLOUD,
        gatewayName = "Cloud",
        item = ConversationHandoffItem(
            id = "hof-1",
            title = "设计评审",
            summary = "Mac 刚完成第一稿",
            sourceDeviceId = "mac-1",
            sourceDeviceName = "MacBook",
            sourcePlatform = "macos",
            createdAtMs = now - 5_000L,
            expiresAtMs = now + 600_000L,
        ),
        connectionGeneration = 1L,
    )

    private fun sampleFreshCheckpoint(running: Boolean = false): DeviceSessionCheckpoint = DeviceSessionCheckpoint(
        deviceId = "mac-1",
        deviceName = "MacBook Pro",
        platform = "macos",
        title = "代码审查",
        summary = "正在检查 Android PR",
        continuity = HandoffContinuityPacket(
            mode = CrossDeviceContinuityContract.MODE_PASSIVE_CHECKPOINT,
            activeTaskStatus = if (running) "running" else "idle",
        ),
        updatedAtMs = now - 60_000L, // 1 min ago (<= 3 min fresh window)
        expiresAtMs = now + 1_740_000L,
    )

    private fun sampleArtifact(): ShelfItem = ShelfItem(
        kind = ShelfItemKind.HTML,
        label = "交互原型",
        target = "html:m1:0:0",
        nodeId = Uuid.random(),
        messageId = "m1",
    )

    @Test
    fun idleStateIsCompletelyEmptyNone() {
        val slot = ChatTopRightDynamicSlotResolver.resolve(TopRightSlotInputs(nowMs = now))
        assertEquals(TopRightDynamicSlot.None, slot)
    }

    @Test
    fun strictSevenLevelPriorityOrderIsEnforced() {
        val dew = ReturnDewPayload.ClipboardText("https://amber.example/spec", isUrl = true, capturedAtMs = now - 3_000L)
        val whisper = ProactiveWhisperEvent("w1", "早安提醒", "今天有两个会议", "云端")
        val artifact = sampleArtifact()

        // All 7 active -> L1 Approval wins (with breathing ring, non-dismissible)
        val l1Approval = ChatTopRightDynamicSlotResolver.resolve(
            TopRightSlotInputs(
                hasPendingCrossDeviceApproval = true,
                primaryCrossDeviceApproval = sampleApproval(),
                hasActiveVirtualScreenOrControl = true,
                hasRecoverableFailure = true,
                incomingHandoffs = listOf(sampleHandoff()),
                returnDew = dew,
                proactiveWhisper = whisper,
                offscreenHighValueArtifact = artifact,
                nowMs = now,
            ),
        ) as TopRightDynamicSlot.Active
        assertEquals(TopRightSlotPriority.L1_APPROVAL, l1Approval.priority)
        assertEquals(TopRightSlotTone.ACCENT, l1Approval.tone)
        assertTrue(l1Approval.showBreathingRing)
        assertFalse(l1Approval.dismissible)

        // Drop Approval -> L1 Emergency Stop wins (red, no breathing ring, non-dismissible)
        val l1Stop = ChatTopRightDynamicSlotResolver.resolve(
            TopRightSlotInputs(
                hasActiveVirtualScreenOrControl = true,
                hasRecoverableFailure = true,
                incomingHandoffs = listOf(sampleHandoff()),
                returnDew = dew,
                proactiveWhisper = whisper,
                offscreenHighValueArtifact = artifact,
                nowMs = now,
            ),
        ) as TopRightDynamicSlot.Active
        assertEquals(TopRightSlotPriority.L1_EMERGENCY_STOP, l1Stop.priority)
        assertEquals(TopRightSlotTone.DANGER_RED, l1Stop.tone)
        assertFalse(l1Stop.showBreathingRing)
        assertFalse(l1Stop.dismissible)

        // Drop Stop -> L1 Retry wins (warm orange)
        val l1Retry = ChatTopRightDynamicSlotResolver.resolve(
            TopRightSlotInputs(
                hasRecoverableFailure = true,
                isGenerating = false,
                incomingHandoffs = listOf(sampleHandoff()),
                returnDew = dew,
                proactiveWhisper = whisper,
                offscreenHighValueArtifact = artifact,
                nowMs = now,
            ),
        ) as TopRightDynamicSlot.Active
        assertEquals(TopRightSlotPriority.L1_RETRY, l1Retry.priority)
        assertEquals(TopRightSlotTone.WARNING_ORANGE, l1Retry.tone)
        assertFalse(l1Retry.showBreathingRing)

        // Drop Retry -> L2 Continuity wins (handoff/relay/fresh checkpoint)
        val l2Continuity = ChatTopRightDynamicSlotResolver.resolve(
            TopRightSlotInputs(
                remoteCheckpoints = listOf(sampleFreshCheckpoint(running = true)),
                returnDew = dew,
                proactiveWhisper = whisper,
                offscreenHighValueArtifact = artifact,
                nowMs = now,
            ),
        ) as TopRightDynamicSlot.Active
        assertEquals(TopRightSlotPriority.L2_CONTINUITY, l2Continuity.priority)
        assertTrue(l2Continuity.showRemoteProgressRing)
        assertFalse(l2Continuity.showBreathingRing)

        // Drop Continuity -> L2 Return Dew wins
        val l2Dew = ChatTopRightDynamicSlotResolver.resolve(
            TopRightSlotInputs(
                returnDew = dew,
                proactiveWhisper = whisper,
                offscreenHighValueArtifact = artifact,
                nowMs = now,
            ),
        ) as TopRightDynamicSlot.Active
        assertEquals(TopRightSlotPriority.L2_RETURN_DEW, l2Dew.priority)
        assertFalse(l2Dew.showBreathingRing)

        // Drop Dew -> L2 Whisper wins
        val l2Whisper = ChatTopRightDynamicSlotResolver.resolve(
            TopRightSlotInputs(
                proactiveWhisper = whisper,
                offscreenHighValueArtifact = artifact,
                nowMs = now,
            ),
        ) as TopRightDynamicSlot.Active
        assertEquals(TopRightSlotPriority.L2_WHISPER, l2Whisper.priority)

        // Drop Whisper -> L3 Offscreen High-Value Artifact wins (monochrome)
        val l3Artifact = ChatTopRightDynamicSlotResolver.resolve(
            TopRightSlotInputs(
                offscreenHighValueArtifact = artifact,
                nowMs = now,
            ),
        ) as TopRightDynamicSlot.Active
        assertEquals(TopRightSlotPriority.L3_OFFSCREEN_ARTIFACT, l3Artifact.priority)
        assertEquals(TopRightSlotTone.MONOCHROME, l3Artifact.tone)
    }

    @Test
    fun returnDewExpiresAfterTtlAndRetractsWhenUserStartsTyping() {
        val freshDew = ReturnDewPayload.ClipboardText("https://example.com/pr/42", isUrl = true, capturedAtMs = now - 5_000L)
        assertTrue(
            ChatTopRightDynamicSlotResolver.resolve(
                TopRightSlotInputs(returnDew = freshDew, nowMs = now),
            ) is TopRightDynamicSlot.Active,
        )

        // Retracts immediately once user begins typing
        assertEquals(
            TopRightDynamicSlot.None,
            ChatTopRightDynamicSlotResolver.resolve(
                TopRightSlotInputs(returnDew = freshDew, userStartedTypingSinceDew = true, nowMs = now),
            ),
        )

        // Retracts after 18s TTL
        val expiredDew = freshDew.copy(capturedAtMs = now - ChatTopRightDynamicSlotResolver.RETURN_DEW_TTL_MS - 1L)
        assertEquals(
            TopRightDynamicSlot.None,
            ChatTopRightDynamicSlotResolver.resolve(
                TopRightSlotInputs(returnDew = expiredDew, nowMs = now),
            ),
        )

        // High-intent clipboard classification
        assertTrue(ReturnDewDetector.isHighIntentClipboardText("https://docs.amber.ai/plan"))
        assertTrue(ReturnDewDetector.isHighIntentClipboardText("为什么这个接口返回 404？"))
        assertFalse(ReturnDewDetector.isHighIntentClipboardText("ok"))
        assertFalse(ReturnDewDetector.isHighIntentClipboardText("   "))
    }

    @Test
    fun continuityAcceptsRelayAndIgnoresStaleCheckpointOverThreeMinutes() {
        val staleCheckpoint = sampleFreshCheckpoint().copy(updatedAtMs = now - 4 * 60_000L)
        assertEquals(
            TopRightDynamicSlot.None,
            ChatTopRightDynamicSlotResolver.resolve(
                TopRightSlotInputs(remoteCheckpoints = listOf(staleCheckpoint), nowMs = now),
            ),
        )

        val relay = RelayItemMeta(
            id = "rel-1",
            kind = "file",
            sourceDeviceId = "ios-1",
            sourceDeviceName = "iPhone",
            sourcePlatform = "ios",
            filename = "report.pdf",
        )
        val resolved = ChatTopRightDynamicSlotResolver.resolve(
            TopRightSlotInputs(incomingRelays = listOf(relay), nowMs = now),
        ) as TopRightDynamicSlot.Active
        assertEquals(TopRightSlotPriority.L2_CONTINUITY, resolved.priority)
        assertEquals("report.pdf", resolved.continuity?.title)
        assertEquals("iPhone", resolved.continuity?.sourceLabel)
    }

    @Test
    fun expiredRelaysAndDismissedFailuresDoNotMaskTheNextAction() {
        val expired = RelayItemMeta(id = "expired", kind = "file", expiresAtMs = now - 1)
        assertEquals(TopRightDynamicSlot.None, ChatTopRightDynamicSlotResolver.resolve(
            TopRightSlotInputs(incomingRelays = listOf(expired), nowMs = now),
        ))
        val hidden = TopRightSlotInputs(
            hasRecoverableFailure = true,
            recoverableFailureId = "first",
            dismissedKeys = setOf("l1:retry:first"),
            nowMs = now,
        )
        assertEquals(TopRightDynamicSlot.None, ChatTopRightDynamicSlotResolver.resolve(hidden))
        val active = ChatTopRightDynamicSlotResolver.resolve(hidden.copy(recoverableFailureId = "second"))
            as TopRightDynamicSlot.Active
        assertEquals("l1:retry:second", active.dismissKey)
    }

    @Test
    fun voiceCallHangupOverTwentySecondsTriggersWhisperAndOffscreenArtifactFiltersVisible() {
        // <= 20s voice call does not trigger whisper
        assertEquals(
            TopRightDynamicSlot.None,
            ChatTopRightDynamicSlotResolver.resolve(
                TopRightSlotInputs(recentVoiceCallDurationSec = 20, nowMs = now),
            ),
        )

        // > 20s voice call triggers whisper with 整理纪要 prompt
        val whisperSlot = ChatTopRightDynamicSlotResolver.resolve(
            TopRightSlotInputs(recentVoiceCallDurationSec = 45, nowMs = now),
        ) as TopRightDynamicSlot.Active
        assertEquals(TopRightSlotPriority.L2_WHISPER, whisperSlot.priority)
        assertEquals("整理纪要", whisperSlot.whisper?.actionLabel)
        assertTrue(whisperSlot.whisper?.isVoiceCallSummary == true)

        // Offscreen artifact finder skips visible items and skips low-value WEB links
        val visibleNode = Uuid.random()
        val offscreenNode = Uuid.random()
        val items = listOf(
            ShelfItem(ShelfItemKind.WEB, "ref", "https://example.com", offscreenNode, "m0"),
            ShelfItem(ShelfItemKind.IMAGE, "visible.png", "file:///v.png", visibleNode, "m1"),
            ShelfItem(ShelfItemKind.MINI_APP, "预算表", "app-1", offscreenNode, "m2"),
        )
        val found = ChatTopRightDynamicSlotResolver.findOffscreenHighValueArtifact(
            shelfItems = items,
            visibleKeyStrings = setOf("node:$visibleNode"),
            hasMessages = true,
        )
        assertEquals("预算表", found?.label)

        // When all high-value items are visible, returns null
        assertNull(
            ChatTopRightDynamicSlotResolver.findOffscreenHighValueArtifact(
                shelfItems = items,
                visibleKeyStrings = setOf("node:$visibleNode", "node:$offscreenNode"),
                hasMessages = true,
            ),
        )
    }
}
