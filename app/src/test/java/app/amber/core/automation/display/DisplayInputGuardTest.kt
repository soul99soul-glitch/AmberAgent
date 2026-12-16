package app.amber.core.automation.display

import android.app.Application
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import android.view.Display
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import app.amber.core.automation.ScreenAction
import app.amber.core.automation.ScreenActionKind
import app.amber.core.automation.ScreenSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DisplayInputGuardTest {

    @Test
    fun defaultVirtualDisplayDimensionsAreExactPortraitNineSixteenAt320Dpi() {
        assertEquals(720, AmberDisplayUserService.DEFAULT_WIDTH)
        assertEquals(1280, AmberDisplayUserService.DEFAULT_HEIGHT)
        assertEquals(320, AmberDisplayUserService.DEFAULT_DPI)
        assertEquals(
            AmberDisplayUserService.DEFAULT_WIDTH * 16,
            AmberDisplayUserService.DEFAULT_HEIGHT * 9,
        )
    }

    @Test
    fun unsupportedBackTransactionFailsClosedWithoutThrowing() {
        val legacy = IAmberDisplayService.Stub.asInterface(Binder())
        val connection = object : BinderDisplayConnection(legacy) {
            override fun disconnect() = Unit
        }
        assertEquals(0, connection.pressBack(1L, 4, "com.example.app"))
    }

    @Test
    fun backAtRootReturnsWithoutInjectingEitherKeyEvent() {
        val top = android.content.ComponentName("com.example.app", "Home")
        assertNull(isTaskRoot(2, top, null))
        assertNull(isTaskRoot(2, null, top))
        assertNull(isTaskRoot(2, null, null))
        assertEquals(true, isTaskRoot(1, top, null))
        assertEquals(true, isTaskRoot(2, top, top))
        assertEquals(false, isTaskRoot(2, top, android.content.ComponentName("com.example.app", "Other")))
        val backend = FakeDisplayServiceBackend()
        val service = AmberDisplayUserService(backend, onDestroyProcess = {})
        val texture = SurfaceTexture(12)
        val surface = Surface(texture)
        val pkg = "com.example.app"
        try {
            val id = service.createDisplay("back", pkg, 1L, 720, 1280, 320, surface)
            backend.root = true
            assertEquals(0, service.pressBack(1L, id, pkg))
            assertEquals(0, service.launchOnDisplay(1L, id, pkg))
            assertEquals(0, service.pressBack(1L, id, "com.example.wrong"))
            assertEquals(AmberDisplayUserService.BACK_AT_ROOT, service.pressBack(1L, id, pkg))
            assertFalse(service.injectKey(1L, id, pkg, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)))
            backend.root = null
            assertEquals(0, service.pressBack(1L, id, pkg))
            assertTrue(backend.injectedEvents.isEmpty())
            backend.root = false
            assertEquals(1, service.pressBack(1L, id, pkg))
            assertEquals(2, backend.injectedEvents.size)
        } finally {
            surface.release()
            texture.release()
        }
    }

    @Test
    fun displayIdReadBackMismatchRefusesMotionAndKeyInjection() {
        val backend = FakeDisplayServiceBackend(readBackDisplayIdOverride = { Display.DEFAULT_DISPLAY })
        val service = AmberDisplayUserService(backend, onDestroyProcess = {})
        val texture = SurfaceTexture(10)
        val surface = Surface(texture)
        val motion = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 100f, 100f, 0)
        val key = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B)
        try {
            val displayId = service.createDisplay("run-1", "com.example.app", 1L, 720, 1280, 320, surface)
            assertEquals(12, displayId)

            backend.readBackDisplayIdOverride = { it }
            assertFalse(service.injectMotion(1L, displayId, "com.example.app", motion))
            assertEquals(0, service.launchOnDisplay(1L, displayId, "com.example.app"))
            assertFalse(service.injectKey(1L, displayId, "com.other.app", key))
            backend.readBackDisplayIdOverride = { Display.DEFAULT_DISPLAY }

            // Readback returned 0 instead of 12 -> MUST refuse injection and invoke injectInputEvent 0 times.
            assertFalse(service.injectMotion(1L, displayId, "com.example.app", motion))
            assertFalse(service.injectKey(1L, displayId, "com.example.app", key))
            assertEquals(0, backend.injectedEvents.size)

            // Readback returns wrong non-zero display (99 != 12) -> still refused.
            backend.readBackDisplayIdOverride = { 99 }
            assertFalse(service.injectMotion(1L, displayId, "com.example.app", motion))
            assertFalse(service.injectKey(1L, displayId, "com.example.app", key))
            assertEquals(0, backend.injectedEvents.size)

            // Readback matches 12 -> injection succeeds.
            backend.readBackDisplayIdOverride = { it }
            assertTrue(service.injectMotion(1L, displayId, "com.example.app", motion))
            assertTrue(service.injectKey(1L, displayId, "com.example.app", key))
            assertEquals(2, backend.injectedEvents.size)
        } finally {
            motion.recycle()
            surface.release()
            texture.release()
        }
    }

    @Test
    fun userServiceRejectsDefaultDisplayAndStaleGenerationAndInvalidUid() {
        // Root UID 0 rejected.
        val rootBackend = FakeDisplayServiceBackend(uidValue = 0)
        val rootService = AmberDisplayUserService(rootBackend, onDestroyProcess = {})
        val texture = SurfaceTexture(11)
        val surface = Surface(texture)
        val motion = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 20f, 20f, 0)
        try {
            assertEquals(
                AmberDisplayUserService.ERR_INVALID_UID,
                rootService.createDisplay("run-root", "com.example.app", 1L, 720, 1280, 320, surface),
            )

            val shellBackend = FakeDisplayServiceBackend(uidValue = AmberDisplayUserService.SHELL_UID)
            val shellService = AmberDisplayUserService(shellBackend, onDestroyProcess = {})
            val displayId = shellService.createDisplay("run-shell", "com.example.app", 5L, 720, 1280, 320, surface)
            assertEquals(12, displayId)

            // Display 0 is always forbidden.
            assertFalse(shellService.injectMotion(5L, Display.DEFAULT_DISPLAY, "com.example.app", motion))
            assertEquals(
                AmberDisplayUserService.ERR_INVALID_DISPLAY_ID,
                shellService.launchOnDisplay(5L, Display.DEFAULT_DISPLAY, "com.example.app"),
            )

            // Stale generation is forbidden.
            assertFalse(shellService.injectMotion(4L, displayId, "com.example.app", motion))
            assertEquals(
                AmberDisplayUserService.ERR_STALE_GENERATION,
                shellService.launchOnDisplay(4L, displayId, "com.example.app"),
            )

            // Arbitrary URI / shell injection string rejected.
            assertEquals(
                AmberDisplayUserService.ERR_INVALID_PACKAGE,
                shellService.launchOnDisplay(5L, displayId, "intent:#Intent;end"),
            )
            assertEquals(
                AmberDisplayUserService.ERR_INVALID_PACKAGE,
                shellService.launchOnDisplay(5L, displayId, "com.example.app; rm -rf /"),
            )

            // The package is immutable from display creation, including the very first launch.
            assertEquals(
                AmberDisplayUserService.ERR_PACKAGE_MISMATCH,
                shellService.launchOnDisplay(5L, displayId, "com.other.app"),
            )
            assertTrue(shellBackend.launchedPackages.isEmpty())
            assertEquals(0, shellService.launchOnDisplay(5L, displayId, "com.example.app"))
            assertEquals(
                AmberDisplayUserService.ERR_PACKAGE_MISMATCH,
                shellService.launchOnDisplay(5L, displayId, "com.other.app"),
            )

            // destroy() releases virtual display and rejects further calls.
            var processExited = false
            val destroyable = AmberDisplayUserService(shellBackend, onDestroyProcess = { processExited = true })
            val vd2 = destroyable.createDisplay("run-2", "com.example.app", 6L, 720, 1280, 320, surface)
            assertEquals(12, vd2)
            destroyable.destroy()
            assertTrue(processExited)
            assertTrue(shellBackend.releaseCount >= 1)
            assertFalse(destroyable.injectMotion(6L, vd2, "com.example.app", motion))
        } finally {
            motion.recycle()
            surface.release()
            texture.release()
        }
    }

    @Test
    fun userServiceRequiresMandatoryFlagsNeverUsesForbiddenFlagsAndNeverDowngrades() {
        val texture = SurfaceTexture(12)
        val surface = Surface(texture)
        try {
            // 1. Verify required flags are set and AUTO_MIRROR / SECURE are never set.
            val backend = FakeDisplayServiceBackend()
            val service = AmberDisplayUserService(backend, onDestroyProcess = {})
            val vd = service.createDisplay("run-flags", "com.example.app", 1L, 720, 1280, 320, surface)
            assertEquals(12, vd)
            val usedFlags = backend.requestedFlags.last()
            assertTrue((usedFlags and DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC) != 0)
            assertTrue((usedFlags and DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY) != 0)
            assertTrue((usedFlags and FakeDisplayServiceBackend.FLAG_OWN_FOCUS) != 0)
            assertTrue((usedFlags and FakeDisplayServiceBackend.FLAG_DESTROY_CONTENT_ON_REMOVAL) != 0)
            assertEquals(0, usedFlags and DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
            assertEquals(0, usedFlags and DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE)

            assertTrue((usedFlags and FakeDisplayServiceBackend.FLAG_KEEP_TOP_FOCUS) != 0)
            val rejectTrustedBackend = FakeDisplayServiceBackend(rejectTrustedFlag = true)
            val rejectTrustedService = AmberDisplayUserService(rejectTrustedBackend, onDestroyProcess = {})
            assertEquals(AmberDisplayUserService.ERR_FLAG_REJECTED,
                rejectTrustedService.createDisplay("run-no-trusted", "com.example.app", 2L, 720, 1280, 320, surface))
            assertEquals(listOf(usedFlags), rejectTrustedBackend.requestedFlags)

            // 3. When required flags are rejected, fails with ERR_FLAG_REJECTED — never drops OWN_FOCUS.
            val rejectAllBackend = FakeDisplayServiceBackend(rejectAllFlags = true)
            val rejectAllService = AmberDisplayUserService(rejectAllBackend, onDestroyProcess = {})
            assertEquals(
                AmberDisplayUserService.ERR_FLAG_REJECTED,
                rejectAllService.createDisplay("run-reject", "com.example.app", 3L, 720, 1280, 320, surface),
            )
            assertTrue(
                rejectAllBackend.requestedFlags.all { flags ->
                    (flags and FakeDisplayServiceBackend.FLAG_OWN_FOCUS) != 0 &&
                        (flags and FakeDisplayServiceBackend.FLAG_DESTROY_CONTENT_ON_REMOVAL) != 0
                },
            )

            // 4. Missing OWN_FOCUS flag constant -> ERR_MISSING_REQUIRED_FLAG.
            val missingFlagBackend = FakeDisplayServiceBackend(ownFocusAvailable = false)
            val missingFlagService = AmberDisplayUserService(missingFlagBackend, onDestroyProcess = {})
            assertEquals(
                AmberDisplayUserService.ERR_MISSING_REQUIRED_FLAG,
                missingFlagService.createDisplay("run-missing", "com.example.app", 4L, 720, 1280, 320, surface),
            )

            // 5. API < 34 -> ERR_API_UNSUPPORTED.
            val lowApiBackend = FakeDisplayServiceBackend(apiLevel = 33)
            val lowApiService = AmberDisplayUserService(lowApiBackend, onDestroyProcess = {})
            assertEquals(
                AmberDisplayUserService.ERR_API_UNSUPPORTED,
                lowApiService.createDisplay("run-low-api", "com.example.app", 5L, 720, 1280, 320, surface),
            )
        } finally {
            surface.release()
            texture.release()
        }
    }

    @Test
    fun virtualAccessibilityControllerWithoutKeyInjectorRejectsKeysAndDefaultDisplaySnapshots() {
        val controller = VirtualDisplayAccessibilityController(
            displayId = 15,
            generation = 4L,
            expectedPackageName = "com.example.target",
            isGenerationValid = { true },
            displayBoundsProvider = { Rect(0, 0, 720, 1280) },
            motionInjector = { true },
            windowsProvider = { emptyList() },
        )

        assertFalse(controller.back())
        assertFalse(controller.pressEnter())
        assertFalse(controller.home())
        assertFalse(controller.returnToHostApp("app.amber.agent"))

        // With empty windows on virtual display, never falls back to Display 0.
        assertNull(controller.captureScreenSnapshot())

        // Snapshot ID from Display 0 (no vd:{displayId}:{generation}: prefix) is rejected.
        val foreignReceipt = controller.performScreenAction(
            snapshot = ScreenSnapshot(
                id = "physical-sha256-hash",
                packageName = "com.example.target",
                windowId = 1,
                nodes = emptyList(),
            ),
            action = ScreenAction(ScreenActionKind.CLICK, "0"),
        )
        assertEquals("stale_snapshot", foreignReceipt.status)
        assertEquals("snapshot_display_or_generation_mismatch", foreignReceipt.reason)
        assertFalse(foreignReceipt.dispatched)

        // Verify snapshot ID format helper matches frozen contract.
        val formatted = VirtualDisplayAccessibilityController.formatSnapshotId(15, 4L, 7L, "deadbeef")
        assertTrue(formatted.startsWith("vd:15:4:7"))
    }

    @Test
    fun virtualControllerKeysRequireCurrentGenerationAndMatchingReadbackForEachEvent() {
        val backend = FakeDisplayServiceBackend()
        val service = AmberDisplayUserService(backend, onDestroyProcess = {})
        val texture = SurfaceTexture(13)
        val surface = Surface(texture)
        val pkg = "com.example.target"
        try {
            val id = service.createDisplay("run-keys", pkg, 4L, 720, 1280, 320, surface)
            assertTrue(id > Display.DEFAULT_DISPLAY)
            assertEquals(0, service.launchOnDisplay(4L, id, pkg))
            var valid = true
            val readbacks = mutableListOf<Int>()
            backend.readBackDisplayIdOverride = { requestedId ->
                readbacks += requestedId
                requestedId
            }
            val controller = VirtualDisplayAccessibilityController(
                displayId = id,
                generation = 4L,
                expectedPackageName = pkg,
                isGenerationValid = { valid },
                displayBoundsProvider = { Rect(0, 0, 720, 1280) },
                motionInjector = { false },
                keyInjector = { service.injectKey(4L, id, pkg, it) },
            )

            assertTrue(controller.back())
            assertTrue(controller.pressEnter())
            assertFalse(controller.home())
            assertFalse(controller.returnToHostApp("app.amber.agent"))
            val keys = backend.injectedEvents.map { it as KeyEvent }
            assertEquals(listOf(id, id, id, id), readbacks)
            assertEquals(
                listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_ENTER),
                keys.map { it.keyCode },
            )
            assertEquals(
                listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP, KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP),
                keys.map { it.action },
            )

            valid = false
            assertFalse(controller.back())
            assertEquals(4, readbacks.size)

            valid = true
            backend.readBackDisplayIdOverride = {
                valid = false
                it
            }
            assertFalse(controller.back())
            assertEquals(5, backend.injectedEvents.size)
            assertEquals(KeyEvent.ACTION_DOWN, (backend.injectedEvents.last() as KeyEvent).action)
        } finally {
            service.release(4L, "test_complete")
            surface.release()
            texture.release()
        }
    }

    @Test
    fun shellUidUpgradesSystemAndroidContextToComAndroidShellPackageContext() {
        var requestedPackage: String? = null
        var requestedFlags: Int? = null
        val shellContext = object : android.content.ContextWrapper(null) {
            override fun getOpPackageName(): String = AndroidDisplayServiceBackend.SHELL_PACKAGE
        }
        val systemContext = object : android.content.ContextWrapper(null) {
            override fun getOpPackageName(): String = "android"
            override fun createPackageContext(packageName: String?, flags: Int): android.content.Context {
                requestedPackage = packageName
                requestedFlags = flags
                return shellContext
            }
        }

        val resolved = AndroidDisplayServiceBackend.resolveShellContext(
            base = systemContext,
            uid = AmberDisplayUserService.SHELL_UID,
        )
        assertEquals(AndroidDisplayServiceBackend.SHELL_PACKAGE, requestedPackage)
        assertEquals(android.content.Context.CONTEXT_IGNORE_SECURITY, requestedFlags)
        assertEquals(shellContext, resolved)

        // Already-shell context is returned as-is without redundant createPackageContext.
        requestedPackage = null
        val reused = AndroidDisplayServiceBackend.resolveShellContext(
            base = shellContext,
            uid = AmberDisplayUserService.SHELL_UID,
        )
        assertEquals(shellContext, reused)
        assertEquals(null, requestedPackage)

        // Non-shell UID does not rewrite context.
        val untouched = AndroidDisplayServiceBackend.resolveShellContext(
            base = systemContext,
            uid = 10_123,
        )
        assertEquals(systemContext, untouched)
    }

    @Test
    fun `virtual display launch flags exclude recents and release removes display tasks before releasing display`() {
        val flags = AndroidDisplayServiceBackend.buildVirtualDisplayLaunchFlags()
        assertTrue((flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertTrue((flags and android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK) != 0)
        assertTrue((flags and android.content.Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0)

        val events = mutableListOf<String>()
        val backend = FakeDisplayServiceBackend(onEvent = { events += it })
        val service = AmberDisplayUserService(backend, onDestroyProcess = {})
        val texture = SurfaceTexture(12)
        val surface = Surface(texture)
        try {
            val displayId = service.createDisplay("run-clean", "com.example.target", 5L, 720, 1280, 320, surface)
            assertEquals(12, displayId)

            service.release(5L, "run_finished")
            assertEquals(listOf("removeTasks:12", "release:12"), events)
        } finally {
            surface.release()
            texture.release()
        }
    }

    @Test
    fun `main display power off requires shell uid and generation and always restores on release or destroy`() {
        val powerEvents = mutableListOf<Boolean>()
        var restoreFailures = 0
        val backend = FakeDisplayServiceBackend(
            displayPowerSupported = true,
            onPowerModeChanged = { powerOff ->
                if (!powerOff && restoreFailures > 0) {
                    restoreFailures--
                    error("restore failed")
                }
                powerEvents += powerOff
            },
        )
        val service = AmberDisplayUserService(backend, onDestroyProcess = {})
        val caller = object : Binder() {
            val recipients = mutableListOf<IBinder.DeathRecipient>()
            var rejectsLinks = false

            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
                if (rejectsLinks) throw RemoteException()
                recipients += recipient
            }

            override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
                recipients.remove(recipient)
        }
        val texture = SurfaceTexture(13)
        val surface = Surface(texture)
        try {
            // No active display -> rejected.
            assertEquals(
                AmberDisplayUserService.ERR_STALE_GENERATION,
                service.setMainDisplayPowerOff(1L, true, null),
            )
            assertTrue(powerEvents.isEmpty())

            val displayId = service.createDisplay("run-p1", "com.example.target", 1L, 720, 1280, 320, surface)
            assertEquals(12, displayId)

            val nonShellService = AmberDisplayUserService(FakeDisplayServiceBackend(uidValue = 1000), onDestroyProcess = {})
            assertEquals(AmberDisplayUserService.ERR_INVALID_UID, nonShellService.setMainDisplayPowerOff(1L, true, caller))
            assertEquals(
                AmberDisplayUserService.ERR_STALE_GENERATION,
                service.setMainDisplayPowerOff(99L, true, caller),
            )
            assertEquals(AmberDisplayUserService.ERR_DISPLAY_POWER_UNSUPPORTED, service.setMainDisplayPowerOff(1L, true, null))
            caller.rejectsLinks = true
            assertEquals(AmberDisplayUserService.ERR_DISPLAY_POWER_UNSUPPORTED, service.setMainDisplayPowerOff(1L, true, caller))
            assertTrue(powerEvents.isEmpty())
            caller.rejectsLinks = false
            assertEquals(0, service.setMainDisplayPowerOff(1L, true, caller))
            val firstRecipient = caller.recipients.single()
            assertEquals(listOf(true), powerEvents)

            restoreFailures = 2
            assertEquals(AmberDisplayUserService.ERR_DISPLAY_POWER_UNSUPPORTED, service.setMainDisplayPowerOff(1L, false, null))
            assertEquals(firstRecipient, caller.recipients.single())
            service.release(1L, "done")
            assertEquals(listOf(true, false), powerEvents)
            assertTrue(caller.recipients.isEmpty())

            assertEquals(12, service.createDisplay("run-p2", "com.example.target", 2L, 720, 1280, 320, surface))
            assertEquals(0, service.setMainDisplayPowerOff(2L, true, caller))
            firstRecipient.binderDied()
            assertEquals(listOf(true, false, true), powerEvents)
            caller.recipients.single().binderDied()
            assertEquals(listOf(true, false, true, false), powerEvents)
            assertTrue(caller.recipients.isEmpty())
            assertEquals(0, service.setMainDisplayPowerOff(2L, true, caller))
            service.destroy()
            assertEquals(listOf(true, false, true, false, true, false), powerEvents)
            assertTrue(caller.recipients.isEmpty())

            // Unsupported backend degrades cleanly.
            val unsupportedBackend = FakeDisplayServiceBackend(displayPowerSupported = false)
            val unsupportedService = AmberDisplayUserService(unsupportedBackend, onDestroyProcess = {})
            assertEquals(12, unsupportedService.createDisplay("run-p3", "com.example.target", 3L, 720, 1280, 320, surface))
            assertEquals(
                AmberDisplayUserService.ERR_DISPLAY_POWER_UNSUPPORTED,
                unsupportedService.setMainDisplayPowerOff(3L, true, caller),
            )
            assertTrue(caller.recipients.isEmpty())
        } finally {
            surface.release()
            texture.release()
        }
    }

    @Test
    fun audioMuteLeaseUnmutesOnReleaseBinderDeathDestroyAndCleanupFailureNeverBlocksCreateDisplay() {
        val muteEvents = mutableListOf<Pair<String, Boolean>>()
        var failUnmuteWithException = false
        val backend = FakeDisplayServiceBackend(
            audioMuteSupported = true,
            onAudioMuteChanged = { pkg, muted ->
                if (!muted && failUnmuteWithException) {
                    throw IllegalStateException("audio_policy_unregister_boom")
                }
                muteEvents += pkg to muted
            },
        )
        val service = AmberDisplayUserService(backend, onDestroyProcess = {})
        val caller = object : Binder() {
            val recipients = mutableListOf<IBinder.DeathRecipient>()
            var rejectsLinks = false

            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
                if (rejectsLinks) throw RemoteException("dead")
                recipients += recipient
            }

            override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
                recipients.remove(recipient)
        }
        val texture = SurfaceTexture(14)
        val surface = Surface(texture)
        try {
            // No active display -> stale generation.
            assertEquals(AmberDisplayUserService.ERR_STALE_GENERATION, service.setVirtualAudioMuted(1L, true, caller))
            assertTrue(muteEvents.isEmpty())

            assertEquals(12, service.createDisplay("run-a1", "com.sina.weibo", 1L, 720, 1280, 320, surface))

            // Non-shell UID, stale generation, null callerToken, dead callerToken are rejected.
            val nonShell = AmberDisplayUserService(FakeDisplayServiceBackend(uidValue = 1000), onDestroyProcess = {})
            assertEquals(AmberDisplayUserService.ERR_INVALID_UID, nonShell.setVirtualAudioMuted(1L, true, caller))
            assertEquals(AmberDisplayUserService.ERR_STALE_GENERATION, service.setVirtualAudioMuted(99L, true, caller))
            assertEquals(AmberDisplayUserService.ERR_AUDIO_MUTE_UNSUPPORTED, service.setVirtualAudioMuted(1L, true, null))
            caller.rejectsLinks = true
            assertEquals(AmberDisplayUserService.ERR_AUDIO_MUTE_UNSUPPORTED, service.setVirtualAudioMuted(1L, true, caller))
            caller.rejectsLinks = false

            // Mute + explicit unmute.
            assertEquals(0, service.setVirtualAudioMuted(1L, true, caller))
            assertEquals(listOf("com.sina.weibo" to true), muteEvents)
            assertEquals(1, caller.recipients.size)
            assertEquals(0, service.setVirtualAudioMuted(1L, false, null))
            assertEquals(listOf("com.sina.weibo" to true, "com.sina.weibo" to false), muteEvents)
            assertTrue(caller.recipients.isEmpty())

            // Binder death auto-unmutes and clears lease.
            assertEquals(0, service.setVirtualAudioMuted(1L, true, caller))
            caller.recipients.single().binderDied()
            assertEquals(
                listOf("com.sina.weibo" to true, "com.sina.weibo" to false, "com.sina.weibo" to true, "com.sina.weibo" to false),
                muteEvents,
            )
            assertTrue(caller.recipients.isEmpty())

            // Release unmutes.
            assertEquals(0, service.setVirtualAudioMuted(1L, true, caller))
            service.release(1L, "done")
            assertEquals("com.sina.weibo" to false, muteEvents.last())
            assertTrue(caller.recipients.isEmpty())

            // Cleanup exception during replace MUST NOT block createDisplay for the next generation!
            assertEquals(12, service.createDisplay("run-a2", "com.sina.weibo", 2L, 720, 1280, 320, surface))
            assertEquals(0, service.setVirtualAudioMuted(2L, true, caller))
            failUnmuteWithException = true
            assertEquals(12, service.createDisplay("run-a3", "com.xingin.xhs", 3L, 720, 1008, 320, surface))
            assertTrue("stale audio lease must be cleared even if unmute threw", caller.recipients.isEmpty())

            // Destroy unmutes cleanly.
            failUnmuteWithException = false
            assertEquals(0, service.setVirtualAudioMuted(3L, true, caller))
            service.destroy()
            assertEquals("com.xingin.xhs" to false, muteEvents.last())
            assertTrue(caller.recipients.isEmpty())
        } finally {
            surface.release()
            texture.release()
        }
    }

    private class FakeDisplayServiceBackend(
        private val uidValue: Int = AmberDisplayUserService.SHELL_UID,
        private val apiLevel: Int = 34,
        private val ownFocusAvailable: Boolean = true,
        private val destroyOnRemovalAvailable: Boolean = true,
        private val rejectTrustedFlag: Boolean = false,
        private val rejectAllFlags: Boolean = false,
        var readBackDisplayIdOverride: (Int) -> Int? = { it },
        private val onEvent: (String) -> Unit = {},
        private val displayPowerSupported: Boolean = false,
        private val onPowerModeChanged: (Boolean) -> Unit = {},
        private val audioMuteSupported: Boolean = false,
        private val onAudioMuteChanged: (String, Boolean) -> Unit = { _, _ -> },
    ) : DisplayServiceBackend {
        var root: Boolean? = false
        override fun atTaskRoot(displayId: Int) = root
        val requestedFlags = mutableListOf<Int>()
        val injectedEvents = mutableListOf<InputEvent>()
        val launchedPackages = mutableListOf<String>()
        var releaseCount = 0

        override fun uid(): Int = uidValue

        override fun probeCapabilities(): DisplayCapabilities = DisplayCapabilities(
            apiLevel = apiLevel,
            uid = uidValue,
            ownFocus = apiLevel >= 34 && ownFocusAvailable,
            destroyContentOnRemoval = destroyOnRemovalAvailable,
            trusted = true,
            secondaryActivities = true,
        )

        override fun resolveVirtualDisplayFlags(): ResolvedDisplayFlags = ResolvedDisplayFlags(
            ownFocusFlag = if (ownFocusAvailable) FLAG_OWN_FOCUS else null,
            destroyContentOnRemovalFlag = if (destroyOnRemovalAvailable) FLAG_DESTROY_CONTENT_ON_REMOVAL else null,
            trustedFlag = FLAG_TRUSTED,
            stealTopFocusDisabledFlag = FLAG_KEEP_TOP_FOCUS,
        )

        override fun createVirtualDisplay(
            name: String,
            width: Int,
            height: Int,
            dpi: Int,
            surface: Surface,
            flags: Int,
        ): CreateDisplayBackendResult {
            requestedFlags += flags
            if (rejectAllFlags) return CreateDisplayBackendResult.FlagRejected("rejected")
            if (rejectTrustedFlag && (flags and FLAG_TRUSTED) != 0) {
                return CreateDisplayBackendResult.FlagRejected("trusted_rejected")
            }
            return CreateDisplayBackendResult.Created(
                object : VirtualDisplayHandle {
                    override val displayId: Int = 12
                    override fun release() {
                        releaseCount++
                        onEvent("release:12")
                    }
                },
            )
        }

        override fun launchPackageOnDisplay(displayId: Int, target: String): Boolean {
            launchedPackages += target
            return true
        }

        override fun removeTasksOnDisplay(displayId: Int) {
            onEvent("removeTasks:$displayId")
        }

        override fun setAndReadBackDisplayId(event: InputEvent, displayId: Int): Int? =
            readBackDisplayIdOverride(displayId)

        override fun injectInputEvent(event: InputEvent): Boolean {
            injectedEvents += event
            return true
        }

        override fun setPrimaryPhysicalDisplayPowerMode(powerOff: Boolean): Boolean {
            if (!displayPowerSupported) return false
            onPowerModeChanged(powerOff)
            return true
        }

        override fun setPackageAudioMuted(packageName: String, muted: Boolean): Boolean {
            if (!audioMuteSupported) return false
            onAudioMuteChanged(packageName, muted)
            return true
        }

        companion object {
            const val FLAG_KEEP_TOP_FOCUS = 1 shl 16
            const val FLAG_TRUSTED = 1 shl 10
            const val FLAG_OWN_FOCUS = 1 shl 14
            const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 12
        }
    }
}
