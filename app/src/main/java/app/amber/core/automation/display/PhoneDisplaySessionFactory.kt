package app.amber.core.automation.display

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import app.amber.agent.BuildConfig
import app.amber.core.automation.AccessibilityController
import app.amber.core.automation.AmberAccessibilityService
import app.amber.core.automation.getActiveAccessibilityController
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Factory opening either a [PhysicalDisplaySession] (unchanged physical path) or a
 * generation-bound [VirtualDisplaySession] gated by API 34+, a shell UID 2000 transport, required flags,
 * and device-local [VirtualDisplayProbeStore] verification.
 *
 * When [PhoneDisplayMode.VIRTUAL] is requested and any gate fails, always returns
 * [DisplaySessionOutcome.Unavailable] — NEVER silently falls back to [PhysicalDisplaySession].
 */
class PhoneDisplaySessionFactory internal constructor(
    private val probeStore: VirtualDisplayProbeStore,
    private val displayBridge: DisplayBridge,
    private val virtualDisplayBuildAllowed: () -> Boolean,
    private val apiLevelProvider: () -> Int,
    private val secondaryActivitiesFeatureProvider: () -> Boolean,
    private val physicalControllerProvider: () -> AccessibilityController?,
    private val physicalSessionCreator: (String, AccessibilityController) -> PhysicalDisplaySession,
    private val virtualWindowsProvider: (Int) -> List<AccessibilityWindowInfo>,
    private val accessibilityServiceAvailableProvider: () -> Boolean,
    private val frameSourceCreator: (Int, Int) -> VirtualDisplayFrameSource,
    private val displayWatcherFactory: (displayId: Int, width: Int, height: Int, onInvalidated: (String) -> Unit) -> Closeable?,
    private val deviceReadyForInput: () -> Boolean = { true },
    private val screenOffWakeLockFactory: (onTimeout: () -> Unit) -> Closeable? = { null },
    private val virtualDisplaySizeProvider: () -> Triple<Int, Int, Int> = {
        Triple(
            AmberDisplayUserService.DEFAULT_WIDTH,
            AmberDisplayUserService.DEFAULT_HEIGHT,
            AmberDisplayUserService.DEFAULT_DPI,
        )
    },
    private val autoMuteEnabledProvider: () -> Boolean = { false },
) {

    constructor(
        context: Context,
        probeStore: VirtualDisplayProbeStore,
        displayBridge: DisplayBridge,
        virtualDisplaySizeProvider: () -> Triple<Int, Int, Int> = {
            Triple(
                AmberDisplayUserService.DEFAULT_WIDTH,
                AmberDisplayUserService.DEFAULT_HEIGHT,
                AmberDisplayUserService.DEFAULT_DPI,
            )
        },
        autoMuteEnabledProvider: () -> Boolean = { isPhoneUseVirtualDisplayAutoMuteEnabled(context) },
    ) : this(
        probeStore = probeStore,
        displayBridge = displayBridge,
        virtualDisplayBuildAllowed = { BuildConfig.PHONE_USE_VIRTUAL_DISPLAY_ALLOWED },
        apiLevelProvider = { Build.VERSION.SDK_INT },
        secondaryActivitiesFeatureProvider = {
            try {
                context.packageManager.hasSystemFeature(
                    PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS,
                )
            } catch (_: Throwable) {
                false
            }
        },
        physicalControllerProvider = { getActiveAccessibilityController() },
        physicalSessionCreator = { packageName, controller ->
            PhysicalDisplaySession(context, packageName, controller)
        },
        virtualWindowsProvider = { displayId ->
            AmberAccessibilityService.getActiveService()?.windowsOnDisplay(displayId).orEmpty()
        },
        accessibilityServiceAvailableProvider = { AmberAccessibilityService.getActiveService() != null },
        frameSourceCreator = { width, height -> VirtualDisplayFrameSource(width, height) },
        deviceReadyForInput = { isPhoneDisplayInputReady(context) },
        displayWatcherFactory = { displayId, expectedW, expectedH, onInvalidated ->
            PhoneDisplaySessionFactory.registerDisplayChangeWatcher(context, displayId, expectedW, expectedH, onInvalidated)
        },
        screenOffWakeLockFactory = { onTimeout ->
            PhoneDisplaySessionFactory.acquireScreenOffKeepAwakeLock(context, onTimeout)
        },
        virtualDisplaySizeProvider = virtualDisplaySizeProvider,
        autoMuteEnabledProvider = autoMuteEnabledProvider,
    )

    private val generationCounter = AtomicLong(0L)

    suspend fun open(
        runId: String,
        packageName: String,
        requested: PhoneDisplayMode,
    ): DisplaySessionOutcome = when (requested) {
        PhoneDisplayMode.PHYSICAL -> openPhysical(packageName)
        PhoneDisplayMode.VIRTUAL -> {
            val (width, height, dpi) = virtualDisplaySizeProvider()
            openVirtualInternal(
                runId = runId,
                packageName = packageName,
                width = width,
                height = height,
                dpi = dpi,
                requireProbeVerified = true,
                autoMuteOnLaunch = autoMuteEnabledProvider(),
            )
        }
    }

    /**
     * Opens a virtual display session specifically for [IsolationProbeRunner], bypassing the
     * `probeStore.compatibility() == VERIFIED` precondition while keeping every security and
     * capability gate (API 34+, UID 2000, OWN_FOCUS, DESTROY_CONTENT_ON_REMOVAL) strictly enforced.
     */
    internal suspend fun openForProbe(
        runId: String,
        targetPackageToken: String,
        width: Int = AmberDisplayUserService.DEFAULT_WIDTH,
        height: Int = AmberDisplayUserService.DEFAULT_HEIGHT,
        dpi: Int = AmberDisplayUserService.DEFAULT_DPI,
    ): DisplaySessionOutcome = openVirtualInternal(
        runId = runId,
        packageName = targetPackageToken,
        width = width,
        height = height,
        dpi = dpi,
        requireProbeVerified = false,
        autoMuteOnLaunch = false,
    )

    private fun openPhysical(packageName: String): DisplaySessionOutcome {
        val controller = physicalControllerProvider()
            ?: return DisplaySessionOutcome.Unavailable("accessibility_service_unavailable")
        return DisplaySessionOutcome.Ready(physicalSessionCreator(packageName, controller))
    }

    private suspend fun openVirtualInternal(
        runId: String,
        packageName: String,
        width: Int,
        height: Int,
        dpi: Int,
        requireProbeVerified: Boolean,
        autoMuteOnLaunch: Boolean,
    ): DisplaySessionOutcome {
        if (!virtualDisplayBuildAllowed()) {
            return DisplaySessionOutcome.Unavailable("virtual_display_disabled_by_build")
        }
        if (runId.isBlank() || !AmberDisplayUserService.isAllowedLaunchTarget(packageName) ||
            (requireProbeVerified && packageName.endsWith(AmberDisplayUserService.PROBE_TARGET_SUFFIX))
        ) {
            return DisplaySessionOutcome.Unavailable("invalid_run_or_package")
        }
        val localApi = apiLevelProvider()
        if (localApi < AmberDisplayUserService.MIN_API_LEVEL) {
            return DisplaySessionOutcome.Unavailable("api_below_34:$localApi")
        }
        if (!secondaryActivitiesFeatureProvider()) {
            return DisplaySessionOutcome.Unavailable("secondary_activities_unsupported")
        }
        if (requireProbeVerified) {
            when (val compat = probeStore.compatibility()) {
                VirtualDisplayCompatibility.VERIFIED -> Unit
                VirtualDisplayCompatibility.UNSUPPORTED ->
                    return DisplaySessionOutcome.Unavailable("device_unsupported")
                VirtualDisplayCompatibility.UNVERIFIED ->
                    return DisplaySessionOutcome.Unavailable("isolation_probe_unverified")
                VirtualDisplayCompatibility.FAILED ->
                    return DisplaySessionOutcome.Unavailable("isolation_probe_failed")
            }
        }
        if (!accessibilityServiceAvailableProvider()) {
            return DisplaySessionOutcome.Unavailable("accessibility_service_unavailable")
        }

        if (!deviceReadyForInput()) {
            return DisplaySessionOutcome.Unavailable("device_locked_or_screen_off")
        }
        val sessionRef = AtomicReference<VirtualDisplaySession?>(null)
        val invalidationReason = AtomicReference<String?>(null)
        fun invalidate(reason: String) {
            invalidationReason.compareAndSet(null, reason)
            sessionRef.get()?.invalidate(reason)
        }
        val connected = displayBridge.connect(::invalidate).getOrElse { error ->
            return DisplaySessionOutcome.Unavailable(
                "display_bridge_unavailable:${error.message ?: error.javaClass.simpleName}",
            )
        }

        if (requireProbeVerified && probeStore.compatibility(connected.transportName) != VirtualDisplayCompatibility.VERIFIED) {
            connected.disconnect()
            return DisplaySessionOutcome.Unavailable("isolation_probe_unverified_for_${connected.transportName}")
        }
        val remoteUid = connected.uid()
        if (remoteUid != AmberDisplayUserService.SHELL_UID) {
            connected.disconnect()
            return DisplaySessionOutcome.Unavailable("invalid_display_service_uid:$remoteUid")
        }

        val caps = connected.capabilities()
        if (caps.apiLevel < AmberDisplayUserService.MIN_API_LEVEL) {
            connected.disconnect()
            return DisplaySessionOutcome.Unavailable("service_api_below_34:${caps.apiLevel}")
        }
        if (caps.uid != AmberDisplayUserService.SHELL_UID) {
            connected.disconnect()
            return DisplaySessionOutcome.Unavailable("invalid_display_service_uid:${caps.uid}")
        }
        if (!caps.ownFocus) {
            connected.disconnect()
            return DisplaySessionOutcome.Unavailable("missing_own_focus_flag")
        }
        if (!caps.destroyContentOnRemoval) {
            connected.disconnect()
            return DisplaySessionOutcome.Unavailable("missing_destroy_content_on_removal_flag")
        }
        if (!caps.secondaryActivities) {
            connected.disconnect()
            return DisplaySessionOutcome.Unavailable("secondary_activities_unsupported")
        }

        val frameSource = try {
            frameSourceCreator(width, height)
        } catch (t: Throwable) {
            connected.disconnect()
            return DisplaySessionOutcome.Unavailable("frame_source_init_failed:${t.message}")
        }

        val generation = generationCounter.incrementAndGet()
        val displayId = connected.createDisplay(
            runId = runId,
            authorizedPackageName = packageName,
            generation = generation,
            width = width,
            height = height,
            dpi = dpi,
            surface = frameSource.surface,
        )
        if (displayId <= Display.DEFAULT_DISPLAY) {
            runCatching { frameSource.close() }
            connected.disconnect()
            val detail = if (displayId < 0) {
                AmberDisplayUserService.describeError(displayId)
            } else {
                "invalid_display_id_default"
            }
            return DisplaySessionOutcome.Unavailable("create_display_failed:$detail")
        }

        val watcher = runCatching { displayWatcherFactory(displayId, width, height, ::invalidate) }.getOrNull()
        if (watcher == null) {
            runCatching { connected.release(generation, "display_watcher_unavailable") }
            runCatching { frameSource.close() }
            connected.disconnect()
            return DisplaySessionOutcome.Unavailable("display_watcher_unavailable")
        }

        val session = VirtualDisplaySession(
            runId = runId,
            packageName = packageName,
            displayId = displayId,
            generation = generation,
            width = width,
            height = height,
            dpi = dpi,
            bridge = connected,
            frameSource = frameSource,
            windowsProvider = virtualWindowsProvider,
            displayWatcherCloser = watcher,
            deviceReadyForInput = deviceReadyForInput,
            screenOffWakeLockFactory = screenOffWakeLockFactory,
            autoMuteOnLaunch = autoMuteOnLaunch,
        )
        sessionRef.set(session)
        invalidationReason.get()?.let { reason ->
            session.invalidate(reason)
            return DisplaySessionOutcome.Unavailable(reason)
        }
        if (!session.isGenerationValid) {
            return DisplaySessionOutcome.Unavailable(session.invalidationReason ?: "generation_invalidated")
        }
        return DisplaySessionOutcome.Ready(session)
    }

    companion object {
        private const val SCREEN_OFF_WAKE_LOCK_TAG = "AmberAgent:VirtualDisplayScreenOff"
        private const val SCREEN_OFF_WAKE_LOCK_TIMEOUT_MS = 10L * 60L * 1000L

        @Suppress("DEPRECATION")
        private fun acquireScreenOffKeepAwakeLock(context: Context, onTimeout: () -> Unit): Closeable? {
            val powerManager = context.applicationContext.getSystemService(PowerManager::class.java) ?: return null
            val handler = Handler(Looper.getMainLooper())
            val timeout = Runnable(onTimeout)
            // Restore hardware power before the platform's timed release can let the device sleep.
            if (!handler.postDelayed(timeout, SCREEN_OFF_WAKE_LOCK_TIMEOUT_MS)) return null
            val wakeLock = try {
                powerManager.newWakeLock(
                    PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                    SCREEN_OFF_WAKE_LOCK_TAG,
                ).apply {
                    setReferenceCounted(false)
                    acquire(SCREEN_OFF_WAKE_LOCK_TIMEOUT_MS)
                }
            } catch (e: RuntimeException) {
                handler.removeCallbacks(timeout)
                return null
            }
            return Closeable {
                handler.removeCallbacks(timeout)
                runCatching {
                    if (wakeLock.isHeld) {
                        wakeLock.release()
                    }
                }
            }
        }

        private fun registerDisplayChangeWatcher(
            context: Context,
            targetDisplayId: Int,
            expectedWidth: Int,
            expectedHeight: Int,
            onInvalidated: (String) -> Unit,
        ): Closeable? {
            val dm = context.getSystemService(DisplayManager::class.java) ?: return null
            val initialRotation = dm.getDisplay(targetDisplayId)?.rotation ?: return null
            val mainRotation = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: return null
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit

                override fun onDisplayRemoved(displayId: Int) {
                    if (displayId == targetDisplayId) {
                        onInvalidated("virtual_display_removed")
                    }
                }

                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY && dm.getDisplay(displayId)?.rotation != mainRotation) {
                        onInvalidated("main_display_rotation_changed")
                        return
                    }
                    if (displayId != targetDisplayId) return
                    val display = dm.getDisplay(displayId)
                    if (display == null) {
                        onInvalidated("virtual_display_missing")
                        return
                    }
                    val mode = display.mode
                    val rotationChanged = display.rotation != initialRotation
                    val sizeChanged = mode != null &&
                        (mode.physicalWidth != expectedWidth || mode.physicalHeight != expectedHeight)
                    if (rotationChanged || sizeChanged) {
                        onInvalidated("virtual_display_geometry_changed")
                    }
                }
            }
            val handler = Handler(Looper.getMainLooper())
            val screenOff = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == Intent.ACTION_SCREEN_OFF) onInvalidated("device_locked_or_screen_off")
                }
            }
            dm.registerDisplayListener(listener, handler)
            try {
                context.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
            } catch (e: RuntimeException) {
                dm.unregisterDisplayListener(listener)
                throw e
            }
            // Recheck after registration so removal/rotation during observer setup cannot be missed.
            listener.onDisplayChanged(targetDisplayId)
            listener.onDisplayChanged(Display.DEFAULT_DISPLAY)
            return Closeable {
                runCatching { context.unregisterReceiver(screenOff) }
                runCatching { dm.unregisterDisplayListener(listener) }
            }
        }
    }
}

internal fun isPhoneDisplayInputReady(context: Context): Boolean {
    val keyguard = context.getSystemService(KeyguardManager::class.java)
    val power = context.getSystemService(PowerManager::class.java)
    return power?.isInteractive == true &&
        keyguard != null && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
}
