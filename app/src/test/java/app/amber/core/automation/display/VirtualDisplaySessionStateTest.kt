package app.amber.core.automation.display

import android.app.Application
import android.graphics.SurfaceTexture
import android.os.Handler
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.robolectric.Shadows.shadowOf
import java.io.Closeable
import app.amber.core.automation.AccessibilityController
import app.amber.core.automation.AccessibilityTextMatch
import app.amber.core.automation.ScreenAction
import app.amber.core.automation.ScreenActionKind
import app.amber.core.automation.ScreenSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VirtualDisplaySessionStateTest {

    @Test
    fun generationInvalidationRejectsAllSubsequentLaunchAndInjection() = runTest {
        val bridge = FakeConnectedBridge(displayIdToReturn = 7)
        val framePort = StubFrameReaderPort()
        val factory = createFactory(
            bridge = FakeBridgeConnector(bridge),
            framePortFactory = { framePort },
            probeVerified = true,
        )

        val outcome = factory.open("run-1", "com.example.target", PhoneDisplayMode.VIRTUAL)
        assertTrue(outcome is DisplaySessionOutcome.Ready)
        val session = (outcome as DisplaySessionOutcome.Ready).session as VirtualDisplaySession
        assertEquals(PhoneDisplayMode.VIRTUAL, session.mode)
        assertEquals(7, session.displayId)
        assertEquals(VirtualDisplaySessionState.OPEN, session.state.value)

        assertEquals("com.example.target", bridge.authorizedPackage)
        assertTrue(session.launchTarget())
        assertEquals("com.example.target", bridge.launchedPackage)
        assertEquals(1, bridge.launchCount)

        val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 100f, 200f, 0)
        val key = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
        try {
            assertTrue(session.injectMotion(down))
            assertTrue(session.injectKey(key))
            assertEquals(1, bridge.motionCount)
            assertEquals(1, bridge.keyCount)

            // Simulate Shizuku disconnect while idle.
            session.invalidate("shizuku_binder_dead")
            assertFalse(session.isGenerationValid)
            assertEquals(VirtualDisplaySessionState.SAFE_PAUSED, session.state.value)
            assertEquals(PhoneDisplayMode.VIRTUAL, session.mode) // Never hot-downgrades to PHYSICAL.

            // Every subsequent launch/inject/tap/action must be rejected.
            assertFalse(session.launchTarget())
            assertFalse(session.injectMotion(down))
            assertFalse(session.injectKey(key))
            assertFalse(session.controller.tap(100f, 200f))
            assertEquals(1, bridge.launchCount)
            assertEquals(1, bridge.motionCount)
            assertEquals(1, bridge.keyCount)

            val receipt = session.controller.performScreenAction(
                ScreenSnapshot(
                    id = "vd:7:${session.generation}:1:abcd",
                    packageName = "com.example.target",
                    windowId = 1,
                    nodes = emptyList(),
                ),
                ScreenAction(ScreenActionKind.CLICK, "0"),
            )
            assertEquals("stale_snapshot", receipt.status)
            assertFalse(receipt.dispatched)
        } finally {
            down.recycle()
            session.close("test_end")
        }
    }

    @Test
    fun disconnectDuringInFlightDispatchTransitionsToOutcomeUnknownWithoutReplay() = runTest {
        lateinit var triggerDisconnect: (String) -> Unit
        val bridge = FakeConnectedBridge(
            displayIdToReturn = 9,
            onMotionSideEffect = { triggerDisconnect("shizuku_binder_dead") },
        )
        val factory = createFactory(
            bridge = FakeBridgeConnector(bridge) { callback -> triggerDisconnect = callback },
            framePortFactory = { StubFrameReaderPort() },
            probeVerified = true,
        )

        val session = (factory.open("run-2", "com.example.target", PhoneDisplayMode.VIRTUAL) as DisplaySessionOutcome.Ready)
            .session as VirtualDisplaySession
        val event = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
        try {
            assertTrue(session.launchTarget())
            val injected = session.injectMotion(event)
            assertFalse(injected)
            assertEquals(VirtualDisplaySessionState.OUTCOME_UNKNOWN, session.state.value)
            assertEquals(1, bridge.motionCount) // Invoked once, never replayed.
            assertFalse(session.injectMotion(event))
            assertEquals(1, bridge.motionCount)
        } finally {
            event.recycle()
            session.close("test_end")
        }
    }

    @Test
    fun motionAndKeyRequireAuthorizedTopWindowOnTheSameDisplay() = runTest {
        val bridge = FakeConnectedBridge()
        var currentWindows: (Int) -> List<AccessibilityWindowInfo> = { emptyList() }
        val factory = createFactory(FakeBridgeConnector(bridge), windows = { currentWindows(it) })
        val session = (factory.open("run", "com.example.target", PhoneDisplayMode.VIRTUAL) as DisplaySessionOutcome.Ready)
            .session as VirtualDisplaySession
        val key = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
        try {
            assertTrue(session.launchTarget())
            assertFalse(session.injectKey(key))
            currentWindows = { id -> listOf(appWindow(id, "com.example.target"), appWindow(id, "com.example.other", 1)) }
            assertFalse(session.injectKey(key))
            currentWindows = { listOf(appWindow(Display.DEFAULT_DISPLAY, "com.example.target")) }
            assertFalse(session.injectKey(key))
            assertEquals(0, bridge.keyCount)
            currentWindows = { id -> listOf(appWindow(id, "com.example.target")) }
            assertTrue(session.injectKey(key))
            assertEquals(1, bridge.keyCount)
        } finally {
            session.close("done")
        }
    }

    @Test
    fun earlyDisconnectAndWatcherFailureReleaseAllAcquiredResources() = runTest {
        for (disconnectBeforePublication in listOf(true, false)) {
            val bridge = FakeConnectedBridge()
            val port = StubFrameReaderPort()
            val factory = createFactory(
                FakeBridgeConnector(bridge) { callback ->
                    if (disconnectBeforePublication) callback("shizuku_binder_dead")
                },
                framePortFactory = { port },
                watcherFactory = { _, _, _, _ ->
                    if (disconnectBeforePublication) Closeable {} else error("listener registration failed")
                },
            )
            assertTrue(factory.open("run", "com.example.target", PhoneDisplayMode.VIRTUAL) is DisplaySessionOutcome.Unavailable)
            assertTrue(port.closed)
            assertTrue(bridge.disconnected)
            assertEquals(1, bridge.releaseCount)
            assertEquals(0, bridge.launchCount)
        }
    }

    @Test
    fun launchRejectsAnUnobservableMainDisplayOrAlreadyForegroundTarget() = runTest {
        for (foreground in listOf(null, "com.example.target")) {
            val bridge = FakeConnectedBridge()
            val factory = createFactory(FakeBridgeConnector(bridge), mainWindows = {
                foreground?.let { listOf(appWindow(Display.DEFAULT_DISPLAY, it)) }.orEmpty()
            })
            val session = (factory.open("run", "com.example.target", PhoneDisplayMode.VIRTUAL) as DisplaySessionOutcome.Ready)
                .session as VirtualDisplaySession
            assertFalse(session.launchTarget())
            assertEquals(0, bridge.launchCount)
            assertEquals(
                if (foreground == null) "main_display_unobservable" else "target_already_foreground_on_main_display",
                session.invalidationReason,
            )
        }
    }

    @Test
    fun deviceLockPermanentlyInvalidatesGenerationBeforeNextDispatch() = runTest {
        val bridge = FakeConnectedBridge()
        var unlocked = true
        val factory = createFactory(FakeBridgeConnector(bridge), deviceReadyForInput = { unlocked })
        val session = (factory.open("run", "com.example.target", PhoneDisplayMode.VIRTUAL) as DisplaySessionOutcome.Ready)
            .session as VirtualDisplaySession
        unlocked = false
        assertFalse(session.launchTarget())
        unlocked = true
        assertFalse(session.launchTarget())
        assertEquals(VirtualDisplaySessionState.SAFE_PAUSED, session.state.value)
        assertTrue(bridge.disconnected)
        assertEquals(0, bridge.launchCount)
    }

    @Test
    fun markUnobservableStopsSessionAndClosesResources() = runTest {
        val bridge = FakeConnectedBridge(displayIdToReturn = 5)
        val framePort = StubFrameReaderPort()
        val factory = createFactory(
            bridge = FakeBridgeConnector(bridge),
            framePortFactory = { framePort },
            probeVerified = true,
        )
        val session = (factory.open("run-3", "com.example.target", PhoneDisplayMode.VIRTUAL) as DisplaySessionOutcome.Ready)
            .session as VirtualDisplaySession

        session.markUnobservable("secure_black_frame")
        assertEquals(VirtualDisplaySessionState.UNOBSERVABLE, session.state.value)
        assertFalse(session.isGenerationValid)
        assertTrue(session.frameSource.isClosed)
        assertTrue(framePort.closed)
        assertTrue(bridge.disconnected)
        assertEquals(1, bridge.releaseCount)
        assertFalse(session.launchTarget())
    }

    @Test
    fun factoryReturnsUnavailableOnApiBelow34MissingFlagsFlagRejectedOrInvalidUid() = runTest {
        // 1. API < 34
        val lowApi = createFactory(
            bridge = FakeBridgeConnector(FakeConnectedBridge()),
            apiLevel = 33,
            probeVerified = true,
        ).open("run", "com.example.target", PhoneDisplayMode.VIRTUAL)
        assertTrue(lowApi is DisplaySessionOutcome.Unavailable)
        assertTrue((lowApi as DisplaySessionOutcome.Unavailable).reason.contains("api_below_34"))

        // 2. Missing OWN_FOCUS
        val missingOwnFocusBridge = FakeConnectedBridge(
            caps = validCaps().copy(ownFocus = false),
        )
        val missingOwnFocus = createFactory(
            bridge = FakeBridgeConnector(missingOwnFocusBridge),
            probeVerified = true,
        ).open("run", "com.example.target", PhoneDisplayMode.VIRTUAL)
        assertTrue(missingOwnFocus is DisplaySessionOutcome.Unavailable)
        assertEquals("missing_own_focus_flag", (missingOwnFocus as DisplaySessionOutcome.Unavailable).reason)
        assertTrue(missingOwnFocusBridge.disconnected)

        // 3. Flag rejected during createDisplay
        val flagRejectedBridge = FakeConnectedBridge(
            displayIdToReturn = AmberDisplayUserService.ERR_FLAG_REJECTED,
        )
        val framePort = StubFrameReaderPort()
        val flagRejected = createFactory(
            bridge = FakeBridgeConnector(flagRejectedBridge),
            framePortFactory = { framePort },
            probeVerified = true,
        ).open("run", "com.example.target", PhoneDisplayMode.VIRTUAL)
        assertTrue(flagRejected is DisplaySessionOutcome.Unavailable)
        assertTrue((flagRejected as DisplaySessionOutcome.Unavailable).reason.contains("display_flag_rejected"))
        assertTrue(framePort.closed)
        assertTrue(flagRejectedBridge.disconnected)

        // 4. UID != 2000 (root UID 0 rejected)
        val rootBridge = FakeConnectedBridge(uidValue = 0, caps = validCaps().copy(uid = 0))
        val rootRejected = createFactory(
            bridge = FakeBridgeConnector(rootBridge),
            probeVerified = true,
        ).open("run", "com.example.target", PhoneDisplayMode.VIRTUAL)
        assertTrue(rootRejected is DisplaySessionOutcome.Unavailable)
        assertTrue((rootRejected as DisplaySessionOutcome.Unavailable).reason.contains("invalid_display_service_uid"))
        assertTrue(rootBridge.disconnected)

        // 5. Probe store UNVERIFIED
        val unverified = createFactory(
            bridge = FakeBridgeConnector(FakeConnectedBridge()),
            probeVerified = false,
        ).open("run", "com.example.target", PhoneDisplayMode.VIRTUAL)
        assertTrue(unverified is DisplaySessionOutcome.Unavailable)
        assertEquals("isolation_probe_unverified", (unverified as DisplaySessionOutcome.Unavailable).reason)
    }

    @Test
    fun physicalSessionPreservesExistingBehaviorUnchanged() = runTest {
        val physicalController = RecordingPhysicalController()
        val launchedPackages = mutableListOf<String>()
        val factory = createFactory(
            bridge = FakeBridgeConnector(FakeConnectedBridge()),
            physicalController = physicalController,
            physicalLauncher = { pkg ->
                launchedPackages += pkg
                true
            },
            probeVerified = false, // Physical mode does NOT require virtual probe verification.
        )

        val outcome = factory.open("run-phys", "com.example.app", PhoneDisplayMode.PHYSICAL)
        assertTrue(outcome is DisplaySessionOutcome.Ready)
        val session = (outcome as DisplaySessionOutcome.Ready).session
        assertEquals(PhoneDisplayMode.PHYSICAL, session.mode)
        assertEquals(Display.DEFAULT_DISPLAY, session.displayId)
        assertEquals(0L, session.generation)
        assertSame(physicalController, session.controller)
        assertTrue(session.controller.back())
        assertTrue(session.controller.home())
        assertTrue(session.launchTarget())
        assertEquals(listOf("com.example.app"), launchedPackages)

        session.close("done")
        assertTrue(session.controller.back())
    }

    @Test
    fun screenOffSettingDefaultsFalseAndPersists() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        assertFalse(isPhoneUseVirtualDisplayScreenOffEnabled(context))
        setPhoneUseVirtualDisplayScreenOffEnabled(context, true)
        assertTrue(isPhoneUseVirtualDisplayScreenOffEnabled(context))
        setPhoneUseVirtualDisplayScreenOffEnabled(context, false)
        assertFalse(isPhoneUseVirtualDisplayScreenOffEnabled(context))
    }

    @Test
    fun hardwareScreenOffRestoresDisplayPowerAndReleasesWakeLockOnPauseInvalidateCloseAndFallback() = runTest {
        var wakeLockAcquires = 0
        var wakeLockReleases = 0
        lateinit var onWakeLockTimeout: () -> Unit
        val bridge = FakeConnectedBridge(displayPowerResultCode = 0)
        val factory = createFactory(
            bridge = FakeBridgeConnector(bridge),
            screenOffWakeLockFactory = { onTimeout ->
                onWakeLockTimeout = onTimeout
                wakeLockAcquires++
                Closeable { wakeLockReleases++ }
            },
        )

        val session = (factory.open("run-off", "com.example.target", PhoneDisplayMode.VIRTUAL) as DisplaySessionOutcome.Ready)
            .session as VirtualDisplaySession
        assertFalse(session.mainDisplayPoweredOff.value)
        assertEquals(true, session.enableMainDisplayPowerOff())
        assertTrue(session.mainDisplayPoweredOff.value)
        assertEquals(listOf(true), bridge.powerOffCalls)
        assertEquals(1, wakeLockAcquires)
        assertEquals(0, wakeLockReleases)

        // Pause restores immediately and releases wake lock.
        val activeRun = ActiveVirtualDisplayRun(
            runId = "run-off",
            packageName = "com.example.target",
            goal = "test",
            session = session,
        )
        activeRun.pause()
        assertFalse(session.mainDisplayPoweredOff.value)
        assertEquals(listOf(true, false), bridge.powerOffCalls)
        assertEquals(1, wakeLockReleases)

        // A delayed enable must not undo an explicit pause or view.
        assertNull(session.enableMainDisplayPowerOff())
        session.close("done")

        val timeoutSession = (factory.open("run-timeout", "com.example.target", PhoneDisplayMode.VIRTUAL) as DisplaySessionOutcome.Ready)
            .session as VirtualDisplaySession
        assertEquals(true, timeoutSession.enableMainDisplayPowerOff())
        assertEquals(2, wakeLockAcquires)
        onWakeLockTimeout()
        assertFalse(timeoutSession.mainDisplayPoweredOff.value)
        assertEquals(listOf(true, false, true, false), bridge.powerOffCalls)
        assertEquals(2, wakeLockReleases)
        timeoutSession.invalidate("binder_dead")

        // Unsupported bridge degrades gracefully without crashing or leaking wake lock.
        val unsupportedBridge = FakeConnectedBridge(
            displayPowerResultCode = AmberDisplayUserService.ERR_DISPLAY_POWER_UNSUPPORTED,
        )
        val unsupportedFactory = createFactory(
            bridge = FakeBridgeConnector(unsupportedBridge),
            screenOffWakeLockFactory = {
                wakeLockAcquires++
                Closeable { wakeLockReleases++ }
            },
        )
        val fallbackSession = (unsupportedFactory.open("run-fallback", "com.example.target", PhoneDisplayMode.VIRTUAL)
            as DisplaySessionOutcome.Ready).session as VirtualDisplaySession
        assertEquals(false, fallbackSession.enableMainDisplayPowerOff())
        assertFalse(fallbackSession.mainDisplayPoweredOff.value)
        assertTrue(fallbackSession.isGenerationValid)
        assertEquals(3, wakeLockAcquires)
        assertEquals(3, wakeLockReleases)
        fallbackSession.close("done")

        val noWakeLock = createFactory(bridge = FakeBridgeConnector(bridge))
        val litSession = (noWakeLock.open("run-lit", "com.example.target", PhoneDisplayMode.VIRTUAL)
            as DisplaySessionOutcome.Ready).session as VirtualDisplaySession
        assertEquals(false, litSession.enableMainDisplayPowerOff())
        assertEquals(listOf(true, false, true, false), bridge.powerOffCalls)
        litSession.close("done")
    }

    @Test
    fun foldableDockedSizeProviderCreates720x1008SessionWhileProbeKeepsDefault720x1280() = runTest {
        val bridge = FakeConnectedBridge()
        val createdSizes = mutableListOf<Triple<Int, Int, Int>>()
        val factory = createFactory(
            bridge = FakeBridgeConnector(bridge),
            watcherFactory = { _, w, h, _ ->
                createdSizes += Triple(w, h, 320)
                Closeable {}
            },
            virtualDisplaySizeProvider = {
                Triple(
                    AmberDisplayUserService.FOLDABLE_DOCKED_WIDTH,
                    AmberDisplayUserService.FOLDABLE_DOCKED_HEIGHT,
                    AmberDisplayUserService.FOLDABLE_DOCKED_DPI,
                )
            },
        )

        val dockedSession = (factory.open("run-fold-1", "com.example.target", PhoneDisplayMode.VIRTUAL)
            as DisplaySessionOutcome.Ready).session as VirtualDisplaySession
        assertEquals(720, dockedSession.width)
        assertEquals(1008, dockedSession.height)
        assertEquals(320, dockedSession.dpi)
        val activeRun = ActiveVirtualDisplayRun("run-fold-1", "com.example.target", "goal", dockedSession)
        assertEquals(720f / 1008f, activeRun.displayAspectRatio(), 0.0001f)
        dockedSession.close("done")

        val probeSession = (factory.openForProbe("run-probe-1", AmberDisplayUserService.probeTargetToken(app.amber.agent.BuildConfig.APPLICATION_ID))
            as DisplaySessionOutcome.Ready).session as VirtualDisplaySession
        assertEquals(AmberDisplayUserService.DEFAULT_WIDTH, probeSession.width)
        assertEquals(AmberDisplayUserService.DEFAULT_HEIGHT, probeSession.height)
        probeSession.close("done")
    }

    @Test
    fun autoMuteSettingDefaultsTrueAndPersists() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        assertTrue(isPhoneUseVirtualDisplayAutoMuteEnabled(context))
        setPhoneUseVirtualDisplayAutoMuteEnabled(context, false)
        assertFalse(isPhoneUseVirtualDisplayAutoMuteEnabled(context))
        setPhoneUseVirtualDisplayAutoMuteEnabled(context, true)
        assertTrue(isPhoneUseVirtualDisplayAutoMuteEnabled(context))
    }

    @Test
    fun autoMuteAppliesBeforeLaunchSkipsOnMainDisplayConflictPreservesAcrossPauseAndSupportsLiveToggle() = runTest {
        // 1. Main display conflict -> launchTarget() aborts BEFORE muting (no audio flicker).
        val conflictBridge = FakeConnectedBridge(audioMuteResultCode = 0)
        val conflictFactory = createFactory(
            bridge = FakeBridgeConnector(conflictBridge),
            mainWindows = { listOf(appWindow(Display.DEFAULT_DISPLAY, "com.sina.weibo")) },
            autoMuteEnabledProvider = { true },
        )
        val conflictSession = (conflictFactory.open("run-conflict", "com.sina.weibo", PhoneDisplayMode.VIRTUAL)
            as DisplaySessionOutcome.Ready).session as VirtualDisplaySession
        assertFalse(conflictSession.launchTarget())
        assertTrue("must not mute when target is already foreground on main display", conflictBridge.audioMuteCalls.isEmpty())
        assertFalse(conflictSession.audioMuted.value)

        // 2. Normal launch -> mutes strictly BEFORE launchOnDisplay, survives userPaused, supports live toggle, unmutes on close.
        val order = mutableListOf<String>()
        val bridge = FakeConnectedBridge(
            audioMuteResultCode = 0,
            onOrderEvent = { order += it },
        )
        val factory = createFactory(
            bridge = FakeBridgeConnector(bridge),
            autoMuteEnabledProvider = { true },
        )
        val session = (factory.open("run-mute", "com.sina.weibo", PhoneDisplayMode.VIRTUAL)
            as DisplaySessionOutcome.Ready).session as VirtualDisplaySession
        assertTrue(session.launchTarget())
        assertEquals(listOf("audio_mute:true", "launch"), order)
        assertTrue(session.audioMuted.value)

        val activeRun = ActiveVirtualDisplayRun("run-mute", "com.sina.weibo", "刷微博", session)
        activeRun.pause()
        assertTrue("mute must stay active while userPaused", session.audioMuted.value)

        // Live toggle off -> on while running/paused.
        assertTrue(activeRun.setAudioMuted(false))
        assertFalse(session.audioMuted.value)
        assertTrue(activeRun.setAudioMuted(true))
        assertTrue(session.audioMuted.value)

        // Close unmutes cleanly.
        session.close("done")
        assertFalse(session.audioMuted.value)
        assertEquals(listOf(true, false, true, false), bridge.audioMuteCalls)

        // 3. Probe session never auto-mutes even when preference is true.
        val probeBridge = FakeConnectedBridge(audioMuteResultCode = 0)
        val probeFactory = createFactory(
            bridge = FakeBridgeConnector(probeBridge),
            autoMuteEnabledProvider = { true },
        )
        val probeSession = (probeFactory.openForProbe("run-probe-mute", AmberDisplayUserService.probeTargetToken(app.amber.agent.BuildConfig.APPLICATION_ID))
            as DisplaySessionOutcome.Ready).session as VirtualDisplaySession
        assertTrue(probeSession.launchTarget())
        assertTrue(probeBridge.audioMuteCalls.isEmpty())
        assertFalse(probeSession.audioMuted.value)
        probeSession.close("done")
    }

    private fun validCaps() = DisplayCapabilities(
        apiLevel = 34,
        uid = AmberDisplayUserService.SHELL_UID,
        ownFocus = true,
        destroyContentOnRemoval = true,
        trusted = true,
        secondaryActivities = true,
    )

    private fun createFactory(
        bridge: DisplayBridge,
        apiLevel: Int = 34,
        probeVerified: Boolean = true,
        physicalController: AccessibilityController = RecordingPhysicalController(),
        physicalLauncher: suspend (String) -> Boolean = { true },
        framePortFactory: () -> FrameReaderPort = { StubFrameReaderPort() },
        windows: (Int) -> List<AccessibilityWindowInfo> = { displayId -> listOf(appWindow(displayId, "com.example.target")) },
        mainWindows: () -> List<AccessibilityWindowInfo> = { listOf(appWindow(Display.DEFAULT_DISPLAY, "com.example.host")) },
        deviceReadyForInput: () -> Boolean = { true },
        watcherFactory: (Int, Int, Int, (String) -> Unit) -> Closeable? = { _, _, _, _ -> Closeable {} },
        screenOffWakeLockFactory: (onTimeout: () -> Unit) -> Closeable? = { null },
        virtualDisplaySizeProvider: () -> Triple<Int, Int, Int> = {
            Triple(
                AmberDisplayUserService.DEFAULT_WIDTH,
                AmberDisplayUserService.DEFAULT_HEIGHT,
                AmberDisplayUserService.DEFAULT_DPI,
            )
        },
        autoMuteEnabledProvider: () -> Boolean = { false },

    ): PhoneDisplaySessionFactory {
        val kv = InMemoryProbeKvStore()
        val probeStore = VirtualDisplayProbeStore(
            kv = kv,
            fingerprintProvider = { "fp-1" },
            versionCodeProvider = { 396L },
            environmentSupportedProvider = { apiLevel >= 34 },
        )
        if (probeVerified) {
            probeStore.record(
                IsolationProbeResult(
                    passed = true,
                    disconnectObserved = true,
                    targetDestroyed = true,
                    targetBackObserved = true,
                    mainInputObserved = true,
                    mainScreenInjectedEvents = 0,
                    targetReceivedEvents = 20,
                    textReadBackOk = true,
                    frameMarkerOk = true,
                    focusStable = true,
                    residualAfterDisconnect = 0,
                    leakedToDefaultOnDestroy = false,
                    detail = "ok",
                ),
            )
        }
        return PhoneDisplaySessionFactory(
            probeStore = probeStore,
            displayBridge = bridge,
            virtualDisplayBuildAllowed = { true },
            apiLevelProvider = { apiLevel },
            secondaryActivitiesFeatureProvider = { true },
            physicalControllerProvider = { physicalController },
            physicalSessionCreator = { pkg, ctrl -> PhysicalDisplaySession(pkg, ctrl, physicalLauncher) },
            virtualWindowsProvider = { id -> if (id == Display.DEFAULT_DISPLAY) mainWindows() else windows(id) },
            accessibilityServiceAvailableProvider = { true },
            frameSourceCreator = { w, h -> VirtualDisplayFrameSource(w, h, framePortFactory(), ownWorkerThread = false) },
            displayWatcherFactory = watcherFactory,
            deviceReadyForInput = deviceReadyForInput,
            screenOffWakeLockFactory = screenOffWakeLockFactory,
            virtualDisplaySizeProvider = virtualDisplaySizeProvider,
            autoMuteEnabledProvider = autoMuteEnabledProvider,
        )
    }

    private class FakeBridgeConnector(
        private val connected: ConnectedDisplayBridge,
        private val onRegisterDisconnect: ((String) -> Unit) -> Unit = {},
    ) : DisplayBridge {
        override suspend fun connect(onDisconnected: (String) -> Unit): Result<ConnectedDisplayBridge> {
            onRegisterDisconnect(onDisconnected)
            return Result.success(connected)
        }
    }

    internal class FakeConnectedBridge(
        private val uidValue: Int = AmberDisplayUserService.SHELL_UID,
        private val caps: DisplayCapabilities = DisplayCapabilities(
            apiLevel = 34,
            uid = AmberDisplayUserService.SHELL_UID,
            ownFocus = true,
            destroyContentOnRemoval = true,
            trusted = true,
            secondaryActivities = true,
        ),
        private val displayIdToReturn: Int = 3,
        private val onMotionSideEffect: () -> Unit = {},
        private val displayPowerResultCode: Int = AmberDisplayUserService.ERR_DISPLAY_POWER_UNSUPPORTED,
        private val audioMuteResultCode: Int = AmberDisplayUserService.ERR_AUDIO_MUTE_UNSUPPORTED,
        private val onOrderEvent: (String) -> Unit = {},
    ) : ConnectedDisplayBridge {
        var launchCount = 0
        var authorizedPackage: String? = null
        var launchedPackage: String? = null
        var motionCount = 0
        var keyCount = 0
        var releaseCount = 0
        var disconnected = false
        val powerOffCalls = mutableListOf<Boolean>()
        val audioMuteCalls = mutableListOf<Boolean>()

        override fun uid(): Int = uidValue
        override fun capabilities(): DisplayCapabilities = caps
        override fun createDisplay(
            runId: String,
            authorizedPackageName: String,
            generation: Long,
            width: Int,
            height: Int,
            dpi: Int,
            surface: Surface,
        ): Int {
            authorizedPackage = authorizedPackageName
            return displayIdToReturn
        }

        override fun launchOnDisplay(generation: Long, displayId: Int, packageName: String): Int {
            launchCount++
            launchedPackage = packageName
            onOrderEvent("launch")
            return 0
        }

        override fun injectMotion(generation: Long, displayId: Int, observedPackageName: String, event: MotionEvent): Boolean {
            motionCount++
            onMotionSideEffect()
            return true
        }

        override fun injectKey(generation: Long, displayId: Int, observedPackageName: String, event: KeyEvent): Boolean {
            keyCount++
            return true
        }

        override fun setMainDisplayPowerOff(generation: Long, powerOff: Boolean, callerToken: android.os.IBinder?): Int {
            powerOffCalls += powerOff
            return if (powerOff) displayPowerResultCode else 0
        }

        override fun setVirtualAudioMuted(generation: Long, muted: Boolean, callerToken: android.os.IBinder?): Int {
            audioMuteCalls += muted
            onOrderEvent("audio_mute:$muted")
            return if (muted) audioMuteResultCode else 0
        }

        override fun release(generation: Long, reason: String) {
            releaseCount++
        }

        override fun disconnect() {
            disconnected = true
        }
    }

    internal class StubFrameReaderPort : FrameReaderPort {
        private val texture = SurfaceTexture(1)
        override val maxImages: Int = VirtualDisplayFrameSource.MAX_IMAGES
        override val surface: Surface = Surface(texture)
        var closed: Boolean = false

        override fun setListener(handler: Handler?, listener: (() -> Unit)?) = Unit
        override fun acquireLatestPlane(block: (RawRgbaPlane) -> Unit): Boolean = false
        override fun dropLatestFrame() = Unit
        override fun close() {
            closed = true
            surface.release()
            texture.release()
        }
    }

    private class RecordingPhysicalController : AccessibilityController {
        override suspend fun tap(x: Float, y: Float, durationMillis: Long): Boolean = true
        override suspend fun longPress(x: Float, y: Float, durationMillis: Long): Boolean = true
        override suspend fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMillis: Long): Boolean = true
        override fun setFocusedText(text: String): Boolean = true
        override fun dumpUiTree(maxNodes: Int): String = "physical-tree"
        override fun findTextNodes(query: String, maxNodes: Int): List<AccessibilityTextMatch> = emptyList()
        override fun back(): Boolean = true
        override fun home(): Boolean = true
    }
}

internal class InMemoryProbeKvStore : ProbeKvStore {
    private val map = linkedMapOf<String, Any>()
    override fun getString(key: String): String? = map[key] as? String
    override fun getLong(key: String, defaultValue: Long): Long = (map[key] as? Long) ?: defaultValue
    override fun getInt(key: String, defaultValue: Int): Int = (map[key] as? Int) ?: defaultValue
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = (map[key] as? Boolean) ?: defaultValue
    override fun contains(key: String): Boolean = map.containsKey(key)
    override fun write(values: Map<String, Any>) {
        map.putAll(values)
    }

    override fun clear() {
        map.clear()
    }
}

internal fun appWindow(displayId: Int, pkg: String, layer: Int = 0): AccessibilityWindowInfo {
    val node = AccessibilityNodeInfo.obtain().apply { packageName = pkg }
    return AccessibilityWindowInfo.obtain().also { window ->
        shadowOf(window).apply {
            setType(AccessibilityWindowInfo.TYPE_APPLICATION)
            setId(1)
            setLayer(layer)
            setActive(true)
            setDisplayId(displayId)
            setRoot(node)
        }
    }
}
