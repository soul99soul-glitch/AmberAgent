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
            "relay_send_to_device",
            "device_send_file",
            "device_call",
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

    private fun fakeAsset(slot: PersonaAvatarSlot) = PersonaAvatarAsset(
        slot = slot,
        filePath = "/tmp/${slot.key}.gif",
        mimeType = "image/gif",
        isAnimated = true,
        updatedAtEpochMs = 1L,
        byteSize = 1024L,
    )
}
