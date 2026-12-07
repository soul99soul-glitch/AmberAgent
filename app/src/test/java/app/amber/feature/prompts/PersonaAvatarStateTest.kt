package app.amber.feature.prompts

import app.amber.feature.runtime.ToolActivityStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonaAvatarStateTest {
    @Test
    fun classifiesHandoffSearchingAndWorkingToolsAccurately() {
        val handoffTools = listOf(
            "handoff_to_device",
            "delegate_to",
            "send_to_device",
            "relay_send_to_device",
            "device_send_file",
            "device_call",
            "device_list",
            "device_wake",
            "device_screen_snapshot",
            "device_screen_record",
            "mac_run_task",
        )
        handoffTools.forEach { name ->
            assertEquals("Expected HANDOFF for $name", PersonaAvatarSlot.HANDOFF, classifyPersonaAvatarToolSlot(name))
            assertEquals(
                PersonaAvatarRuntimeState.HANDOFF,
                resolvePersonaAvatarRuntimeState(
                    generating = true,
                    activeToolName = name,
                    activeToolStatus = ToolActivityStatus.RUNNING,
                ),
            )
        }

        val searchingTools = listOf(
            "web_search",
            "search_web",
            "search",
            "memory_search",
            "memory_query",
            "read_file",
            "file_search",
            "grep",
            "calendar_list",
            "mail_search",
            "notes_search",
        )
        searchingTools.forEach { name ->
            assertEquals("Expected SEARCHING for $name", PersonaAvatarSlot.SEARCHING, classifyPersonaAvatarToolSlot(name))
            assertEquals(
                PersonaAvatarRuntimeState.SEARCHING,
                resolvePersonaAvatarRuntimeState(
                    generating = true,
                    activeToolName = name,
                    activeToolStatus = ToolActivityStatus.RUNNING,
                ),
            )
        }

        assertEquals(PersonaAvatarSlot.WORKING, classifyPersonaAvatarToolSlot("python_exec"))
        assertEquals(PersonaAvatarSlot.WORKING, classifyPersonaAvatarToolSlot("phone_tap"))
        assertEquals(
            PersonaAvatarRuntimeState.WORKING,
            resolvePersonaAvatarRuntimeState(generating = true, activeToolName = null),
        )
        assertEquals(
            PersonaAvatarRuntimeState.IDLE,
            resolvePersonaAvatarRuntimeState(generating = false, activeToolName = "agent_idle"),
        )
    }

    @Test
    fun compatibilityStatesNeedsInputAndBlockedTakePriorityAndFallbackGracefully() {
        assertEquals(
            PersonaAvatarRuntimeState.NEEDS_INPUT,
            resolvePersonaAvatarRuntimeState(
                generating = true,
                activeToolName = "ask_user",
                activeToolStatus = ToolActivityStatus.RUNNING,
            ),
        )
        assertEquals(
            PersonaAvatarRuntimeState.NEEDS_INPUT,
            resolvePersonaAvatarRuntimeState(
                generating = true,
                activeToolName = "device_call",
                activeToolStatus = ToolActivityStatus.WAITING_FOR_PERMISSION,
            ),
        )
        assertEquals(
            PersonaAvatarRuntimeState.BLOCKED,
            resolvePersonaAvatarRuntimeState(
                generating = true,
                activeToolName = "web_search",
                blocked = true,
            ),
        )
        assertEquals(
            PersonaAvatarRuntimeState.HANDOFF,
            resolvePersonaAvatarRuntimeState(
                generating = false,
                isHandoffActive = true,
            ),
        )
    }

    @Test
    fun fallbackChainRespectsSlotPriorityAndLeavesDefaultUnchangedWhenEmpty() {
        val emptyPack = PersonaAvatarStatePack()
        assertFalse(emptyPack.hasAnyCustomAvatar)
        for (state in PersonaAvatarRuntimeState.entries) {
            assertNull(emptyPack.resolveAsset(state))
        }

        val idleAsset = fakeAsset(PersonaAvatarSlot.IDLE)
        val workingAsset = fakeAsset(PersonaAvatarSlot.WORKING)
        val handoffAsset = fakeAsset(PersonaAvatarSlot.HANDOFF)

        val idleOnly = PersonaAvatarStatePack(mapOf(PersonaAvatarSlot.IDLE to idleAsset))
        assertEquals(idleAsset, idleOnly.resolveAsset(PersonaAvatarRuntimeState.IDLE))
        assertEquals(idleAsset, idleOnly.resolveAsset(PersonaAvatarRuntimeState.WORKING))
        assertEquals(idleAsset, idleOnly.resolveAsset(PersonaAvatarRuntimeState.HANDOFF))
        assertEquals(idleAsset, idleOnly.resolveAsset(PersonaAvatarRuntimeState.SEARCHING))
        assertEquals(idleAsset, idleOnly.resolveAsset(PersonaAvatarRuntimeState.NEEDS_INPUT))

        val idleAndWorking = PersonaAvatarStatePack(
            mapOf(
                PersonaAvatarSlot.IDLE to idleAsset,
                PersonaAvatarSlot.WORKING to workingAsset,
            ),
        )
        assertEquals(workingAsset, idleAndWorking.resolveAsset(PersonaAvatarRuntimeState.HANDOFF))
        assertEquals(workingAsset, idleAndWorking.resolveAsset(PersonaAvatarRuntimeState.SEARCHING))
        assertEquals(idleAsset, idleAndWorking.resolveAsset(PersonaAvatarRuntimeState.NEEDS_INPUT))
        assertEquals(idleAsset, idleAndWorking.resolveAsset(PersonaAvatarRuntimeState.BLOCKED))

        val withHandoff = PersonaAvatarStatePack(
            mapOf(
                PersonaAvatarSlot.IDLE to idleAsset,
                PersonaAvatarSlot.WORKING to workingAsset,
                PersonaAvatarSlot.HANDOFF to handoffAsset,
            ),
        )
        assertEquals(handoffAsset, withHandoff.resolveAsset(PersonaAvatarRuntimeState.HANDOFF))
        assertEquals(workingAsset, withHandoff.resolveAsset(PersonaAvatarRuntimeState.SEARCHING))
    }

    @Test
    fun museIdleScheduleEnforcesSixToTwelveSecondRestAndVisibilityGates() {
        assertEquals(6_000L, MuseIdleAnimationSchedule.nextIdleRestDelayMs(0f))
        assertEquals(12_000L, MuseIdleAnimationSchedule.nextIdleRestDelayMs(1f))
        assertEquals(9_000L, MuseIdleAnimationSchedule.nextIdleRestDelayMs(0.5f))
        assertEquals(6_000L, MuseIdleAnimationSchedule.nextIdleRestDelayMs(-2f))
        assertEquals(12_000L, MuseIdleAnimationSchedule.nextIdleRestDelayMs(5f))
        assertEquals(9_000L, MuseIdleAnimationSchedule.nextIdleRestDelayMs(Float.NaN))

        assertTrue(MuseIdleAnimationSchedule.shouldAnimate(isForeground = true, isOccluded = false, animatorDurationScale = 1f))
        assertFalse(MuseIdleAnimationSchedule.shouldAnimate(isForeground = false, isOccluded = false, animatorDurationScale = 1f))
        assertFalse(MuseIdleAnimationSchedule.shouldAnimate(isForeground = true, isOccluded = true, animatorDurationScale = 1f))
        assertFalse(MuseIdleAnimationSchedule.shouldAnimate(isForeground = true, isOccluded = false, animatorDurationScale = 0f))

        assertEquals(160, MuseIdleAnimationSchedule.clampedDecodeTargetPx(90))
        assertEquals(200, MuseIdleAnimationSchedule.clampedDecodeTargetPx(200))
        assertEquals(240, MuseIdleAnimationSchedule.clampedDecodeTargetPx(480))
    }

    @Test
    fun formatDetectionRecognizesGifAnimatedWebpAndStaticImages() {
        val gif89a = "GIF89a\u0001\u0000\u0001\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        val detectedGif = detectAvatarMediaFormat(gif89a)
        assertEquals("image/gif", detectedGif?.mimeType)
        assertTrue(detectedGif?.isAnimated == true)

        val animatedWebp = ByteArray(24).apply {
            "RIFF".toByteArray().copyInto(this, 0)
            "WEBP".toByteArray().copyInto(this, 8)
            "VP8X".toByteArray().copyInto(this, 12)
            this[20] = 0x02 // ANIM bit
        }
        val detectedAnimWebp = detectAvatarMediaFormat(animatedWebp)
        assertEquals("image/webp", detectedAnimWebp?.mimeType)
        assertTrue(detectedAnimWebp?.isAnimated == true)

        val staticWebp = ByteArray(24).apply {
            "RIFF".toByteArray().copyInto(this, 0)
            "WEBP".toByteArray().copyInto(this, 8)
            "VP8 ".toByteArray().copyInto(this, 12)
        }
        val detectedStaticWebp = detectAvatarMediaFormat(staticWebp)
        assertEquals("image/webp", detectedStaticWebp?.mimeType)
        assertFalse(detectedStaticWebp?.isAnimated == true)

        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)
        val detectedPng = detectAvatarMediaFormat(png)
        assertEquals("image/png", detectedPng?.mimeType)
        assertFalse(detectedPng?.isAnimated == true)
    }

    @Test
    fun concurrentUnfinishedToolsPrioritizeHandoffOverSearchingOverWorking() {
        assertEquals(
            "send_to_device",
            selectHighestPriorityAvatarTool(listOf("python_exec", "web_search", "send_to_device")),
        )
        assertEquals(
            "device_wake",
            selectHighestPriorityAvatarTool(listOf("screen_tap", "device_wake", "memory_search")),
        )
        assertEquals(
            "web_search",
            selectHighestPriorityAvatarTool(listOf("python_exec", "web_search", "phone_tap")),
        )
        assertEquals(
            "python_exec",
            selectHighestPriorityAvatarTool(listOf("agent_idle", "python_exec")),
        )
        assertNull(selectHighestPriorityAvatarTool(listOf("agent_idle", "  ")))

        assertEquals(
            PersonaAvatarRuntimeState.HANDOFF,
            resolvePersonaAvatarRuntimeState(
                generating = true,
                activeToolStatus = ToolActivityStatus.RUNNING,
                activeToolNames = listOf("python_exec", "web_search", "device_wake"),
            ),
        )
        assertEquals(
            PersonaAvatarRuntimeState.SEARCHING,
            resolvePersonaAvatarRuntimeState(
                generating = true,
                activeToolStatus = ToolActivityStatus.RUNNING,
                activeToolNames = listOf("python_exec", "file_search"),
            ),
        )
    }

    @Test
    fun internalFrameworkMetaToolsStayWorkingInsteadOfSearching() {
        val internalTools = listOf(
            "tool_search",
            "tools_list",
            "tool_policy_explain",
            "search_sources_status",
            "search_strategy_explain",
        )
        internalTools.forEach { name ->
            assertEquals("Expected WORKING for $name", PersonaAvatarSlot.WORKING, classifyPersonaAvatarToolSlot(name))
            assertEquals(
                PersonaAvatarRuntimeState.WORKING,
                resolvePersonaAvatarRuntimeState(
                    generating = true,
                    activeToolName = name,
                    activeToolStatus = ToolActivityStatus.RUNNING,
                ),
            )
        }
        // User-facing search tools remain SEARCHING.
        assertEquals(PersonaAvatarSlot.SEARCHING, classifyPersonaAvatarToolSlot("web_search"))
        assertEquals(PersonaAvatarSlot.SEARCHING, classifyPersonaAvatarToolSlot("memory_search"))
        assertEquals(PersonaAvatarSlot.SEARCHING, classifyPersonaAvatarToolSlot("file_search"))
    }

    @Test
    fun stabilizerEnforcesImmediateEntryDebounceMinDwellStickyHoldAndCrispIdleReturn() {
        var stabilizer = PersonaAvatarStateStabilizer()

        // 1. IDLE -> WORKING enters immediately (0ms).
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.WORKING, nowMs = 1_000L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.displayedState)
        assertTrue(stabilizer.enteredWorkingDirectlyFromIdle)
        assertNull(stabilizer.pendingTarget)

        // 2. IDLE -> WORKING -> HANDOFF is debounced by 400ms (no 2.0s dwell); brief <400ms flash cancels cleanly.
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.HANDOFF, nowMs = 1_100L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.displayedState)
        assertEquals(PersonaAvatarRuntimeState.HANDOFF, stabilizer.pendingTarget)
        assertEquals(400L, stabilizer.nextUpdateDelayMs(nowMs = 1_100L))

        // Back to WORKING before 400ms expires cancels the pending switch.
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.WORKING, nowMs = 1_350L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.displayedState)
        assertNull(stabilizer.pendingTarget)

        // Real HANDOFF tool commits after 400ms debounce.
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.HANDOFF, nowMs = 1_400L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.reduceTimerElapsed(nowMs = 1_799L).displayedState)
        stabilizer = stabilizer.reduceTimerElapsed(nowMs = 1_800L)
        assertEquals(PersonaAvatarRuntimeState.HANDOFF, stabilizer.displayedState)
        assertFalse(stabilizer.enteredWorkingDirectlyFromIdle)
        assertNull(stabilizer.pendingTarget)

        // 3. HANDOFF -> WORKING tool gap sticks for 2.0s; next HANDOFF tool within gap keeps GIF uninterrupted.
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.WORKING, nowMs = 2_100L)
        assertEquals(PersonaAvatarRuntimeState.HANDOFF, stabilizer.displayedState)
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.pendingTarget)
        assertEquals(2_000L, stabilizer.nextUpdateDelayMs(nowMs = 2_100L))

        // Another cross-device call starts 500ms later -> cancels drop to WORKING!
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.HANDOFF, nowMs = 2_600L)
        assertEquals(PersonaAvatarRuntimeState.HANDOFF, stabilizer.displayedState)
        assertNull(stabilizer.pendingTarget)

        // 4. Lateral switch HANDOFF -> SEARCHING respects minActiveDwellMs (2.0s from entry 1800ms -> 3800ms).
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.SEARCHING, nowMs = 2_700L)
        assertEquals(PersonaAvatarRuntimeState.HANDOFF, stabilizer.displayedState)
        assertEquals(1_100L, stabilizer.nextUpdateDelayMs(nowMs = 2_700L))
        stabilizer = stabilizer.reduceTimerElapsed(nowMs = 3_800L)
        assertEquals(PersonaAvatarRuntimeState.SEARCHING, stabilizer.displayedState)

        // 5. Truly finishing to IDLE settles crisply in 300ms (not blocked by 2.0s active dwell).
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.IDLE, nowMs = 4_000L)
        assertEquals(PersonaAvatarRuntimeState.SEARCHING, stabilizer.displayedState)
        assertEquals(300L, stabilizer.nextUpdateDelayMs(nowMs = 4_000L))
        assertEquals(PersonaAvatarRuntimeState.SEARCHING, stabilizer.reduceTimerElapsed(nowMs = 4_299L).displayedState)
        stabilizer = stabilizer.reduceTimerElapsed(nowMs = 4_300L)
        assertEquals(PersonaAvatarRuntimeState.IDLE, stabilizer.displayedState)

        // 6. Urgent NEEDS_INPUT / BLOCKED apply immediately.
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.WORKING, nowMs = 5_000L)
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.NEEDS_INPUT, nowMs = 5_050L)
        assertEquals(PersonaAvatarRuntimeState.NEEDS_INPUT, stabilizer.displayedState)
        stabilizer = stabilizer.reduceInput(PersonaAvatarRuntimeState.BLOCKED, nowMs = 5_060L)
        assertEquals(PersonaAvatarRuntimeState.BLOCKED, stabilizer.displayedState)
    }

    @Test
    fun returningToWorkingFromToolStateEnforcesMinActiveDwellBeforeReEnteringToolState() {
        // Path A: IDLE -> WORKING -> HANDOFF only waits 400ms enter debounce.
        var direct = PersonaAvatarStateStabilizer()
            .reduceInput(PersonaAvatarRuntimeState.WORKING, nowMs = 1_000L)
            .reduceInput(PersonaAvatarRuntimeState.HANDOFF, nowMs = 1_100L)
        assertEquals(400L, direct.nextUpdateDelayMs(nowMs = 1_100L))
        direct = direct.reduceTimerElapsed(nowMs = 1_500L)
        assertEquals(PersonaAvatarRuntimeState.HANDOFF, direct.displayedState)

        // Path B: SEARCHING -> WORKING (after 2.0s sticky hold) -> HANDOFF enforces 2.0s WORKING dwell.
        var fromSearching = PersonaAvatarStateStabilizer()
            .reduceInput(PersonaAvatarRuntimeState.SEARCHING, nowMs = 1_000L)
            .reduceInput(PersonaAvatarRuntimeState.WORKING, nowMs = 1_500L)
            .reduceTimerElapsed(nowMs = 3_500L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, fromSearching.displayedState)
        assertFalse(fromSearching.enteredWorkingDirectlyFromIdle)

        // 200ms after returning to WORKING (at 3700ms), HANDOFF arrives -> must wait until 3500 + 2000 = 5500ms.
        fromSearching = fromSearching.reduceInput(PersonaAvatarRuntimeState.HANDOFF, nowMs = 3_700L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, fromSearching.displayedState)
        assertEquals(1_800L, fromSearching.nextUpdateDelayMs(nowMs = 3_700L))
        assertEquals(PersonaAvatarRuntimeState.WORKING, fromSearching.reduceTimerElapsed(nowMs = 5_499L).displayedState)
        fromSearching = fromSearching.reduceTimerElapsed(nowMs = 5_500L)
        assertEquals(PersonaAvatarRuntimeState.HANDOFF, fromSearching.displayedState)

        // Path C: HANDOFF -> WORKING (after 2.0s sticky hold) -> HANDOFF also enforces 2.0s WORKING dwell.
        var fromHandoff = fromSearching
            .reduceInput(PersonaAvatarRuntimeState.WORKING, nowMs = 6_000L)
            .reduceTimerElapsed(nowMs = 8_000L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, fromHandoff.displayedState)
        assertFalse(fromHandoff.enteredWorkingDirectlyFromIdle)

        fromHandoff = fromHandoff.reduceInput(PersonaAvatarRuntimeState.HANDOFF, nowMs = 8_100L)
        assertEquals(1_900L, fromHandoff.nextUpdateDelayMs(nowMs = 8_100L))
        assertEquals(PersonaAvatarRuntimeState.WORKING, fromHandoff.reduceTimerElapsed(nowMs = 9_999L).displayedState)
        fromHandoff = fromHandoff.reduceTimerElapsed(nowMs = 10_000L)
        assertEquals(PersonaAvatarRuntimeState.HANDOFF, fromHandoff.displayedState)
    }

    @Test
    fun xiaomiTurnSequenceToolSearchThenFastDeviceCallStaysSteadyWorkingThenIdle() {
        var stabilizer = PersonaAvatarStateStabilizer()
        val observedTransitions = mutableListOf(stabilizer.displayedState)

        fun applyRaw(state: PersonaAvatarRuntimeState, nowMs: Long) {
            val before = stabilizer.displayedState
            stabilizer = stabilizer.reduceInput(state, nowMs = nowMs)
            if (stabilizer.displayedState != before) {
                observedTransitions += stabilizer.displayedState
            }
        }

        fun advanceTimer(nowMs: Long) {
            val before = stabilizer.displayedState
            stabilizer = stabilizer.reduceTimerElapsed(nowMs = nowMs)
            if (stabilizer.displayedState != before) {
                observedTransitions += stabilizer.displayedState
            }
        }

        // t=0: User sends message -> model starts generating (IDLE -> WORKING).
        applyRaw(
            resolvePersonaAvatarRuntimeState(generating = true),
            nowMs = 0L,
        )
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.displayedState)

        // t=500..1066: tool_search executes for 566ms -> stays WORKING (internal meta-tool).
        applyRaw(
            resolvePersonaAvatarRuntimeState(
                generating = true,
                activeToolStatus = ToolActivityStatus.RUNNING,
                activeToolNames = listOf("tool_search"),
            ),
            nowMs = 500L,
        )
        advanceTimer(nowMs = 1_066L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.displayedState)
        assertNull(stabilizer.pendingTarget)

        // t=1066..2000: model streams arguments for device_call (not executing yet -> WORKING).
        applyRaw(
            resolvePersonaAvatarRuntimeState(generating = true),
            nowMs = 1_066L,
        )
        advanceTimer(nowMs = 2_000L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.displayedState)

        // t=2000..2038: device_call actually executes for 38ms -> debounced by 400ms, never commits HANDOFF.
        applyRaw(
            resolvePersonaAvatarRuntimeState(
                generating = true,
                activeToolStatus = ToolActivityStatus.RUNNING,
                activeToolNames = listOf("device_call"),
            ),
            nowMs = 2_000L,
        )
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.displayedState)
        assertEquals(PersonaAvatarRuntimeState.HANDOFF, stabilizer.pendingTarget)
        advanceTimer(nowMs = 2_038L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.displayedState)

        // t=2038: device_call completes -> returns to WORKING, cancelling pending HANDOFF.
        applyRaw(
            resolvePersonaAvatarRuntimeState(generating = true),
            nowMs = 2_038L,
        )
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.displayedState)
        assertNull(stabilizer.pendingTarget)

        // t=3000: Turn completes -> settles cleanly to IDLE at 3300ms.
        applyRaw(
            resolvePersonaAvatarRuntimeState(generating = false),
            nowMs = 3_000L,
        )
        advanceTimer(nowMs = 3_299L)
        assertEquals(PersonaAvatarRuntimeState.WORKING, stabilizer.displayedState)
        advanceTimer(nowMs = 3_300L)
        assertEquals(PersonaAvatarRuntimeState.IDLE, stabilizer.displayedState)

        assertEquals(
            listOf(
                PersonaAvatarRuntimeState.IDLE,
                PersonaAvatarRuntimeState.WORKING,
                PersonaAvatarRuntimeState.IDLE,
            ),
            observedTransitions,
        )
    }

    private fun fakeAsset(slot: PersonaAvatarSlot) = PersonaAvatarAsset(
        slot = slot,
        filePath = "/tmp/${slot.key}.gif",
        mimeType = "image/gif",
        isAnimated = true,
        updatedAtEpochMs = 1L,
        byteSize = 1024L,
    )
}
