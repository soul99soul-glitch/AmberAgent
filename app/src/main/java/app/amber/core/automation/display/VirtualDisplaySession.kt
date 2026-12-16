package app.amber.core.automation.display

import android.graphics.Rect
import android.os.Binder
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityWindowInfo
import app.amber.core.automation.AmberAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Generation-bound virtual display session.
 *
 * Fault & isolation semantics (R3 L5/L6/L7/L8):
 * - Bound to a single `(runId, packageName, displayId, generation)`.
 * - Any disconnect, display removal, dimension/rotation change, unobservable screen, or explicit close
 *   immediately invalidates `generation` and rejects all subsequent launch/input calls.
 * - NEVER hot-downgrades to a physical display session.
 * - Distinguishes pre-dispatch interruption (`SAFE_PAUSED`) from mid-dispatch disconnection
 *   (`OUTCOME_UNKNOWN`) so callers reconcile instead of replaying.
 */
class VirtualDisplaySession internal constructor(
    val runId: String,
    val packageName: String,
    override val displayId: Int,
    override val generation: Long,
    val width: Int,
    val height: Int,
    val dpi: Int,
    private val bridge: ConnectedDisplayBridge,
    val frameSource: VirtualDisplayFrameSource,
    private val windowsProvider: (Int) -> List<AccessibilityWindowInfo> = { id ->
        AmberAccessibilityService.getActiveService()?.windowsOnDisplay(id).orEmpty()
    },
    private val displayWatcherCloser: Closeable? = null,
    private val deviceReadyForInput: () -> Boolean = { true },
    private val screenOffWakeLockFactory: (onTimeout: () -> Unit) -> Closeable? = { null },
    private val autoMuteOnLaunch: Boolean = false,
) : PhoneDisplaySession {

    init {
        require(displayId > Display.DEFAULT_DISPLAY) {
            "VirtualDisplaySession requires displayId > DEFAULT_DISPLAY (0), got $displayId"
        }
        require(generation > 0L) {
            "VirtualDisplaySession requires positive generation, got $generation"
        }
    }

    override val mode: PhoneDisplayMode = PhoneDisplayMode.VIRTUAL

    private val generationValid = AtomicBoolean(true)
    private val closed = AtomicBoolean(false)
    private val inFlightDispatch = AtomicBoolean(false)
    private val invalidationReasonRef = AtomicReference<String?>(null)

    private val _state = MutableStateFlow(VirtualDisplaySessionState.OPEN)
    val state: StateFlow<VirtualDisplaySessionState> = _state.asStateFlow()

    private val displayPowerLock = Any()
    private var keepMainDisplayOn = false
    private var screenOffWakeLock: Closeable? = null
    private val _mainDisplayPoweredOff = MutableStateFlow(false)
    val mainDisplayPoweredOff: StateFlow<Boolean> = _mainDisplayPoweredOff.asStateFlow()

    private val audioMuteLock = Any()
    private var audioMuteCallerToken: Binder? = null
    private val _audioMuted = MutableStateFlow(false)
    val audioMuted: StateFlow<Boolean> = _audioMuted.asStateFlow()

    @Volatile internal var userPaused = false
        set(value) {
            field = value
            if (value) {
                restoreMainDisplayPower("user_paused")
            }
        }

    val isGenerationValid: Boolean
        get() {
            if (userPaused || !generationValid.get() || closed.get()) return false
            if (deviceReadyForInput()) return true
            invalidate("device_locked_or_screen_off")
            return false
        }

    val invalidationReason: String?
        get() = invalidationReasonRef.get()

    override val controller: VirtualDisplayAccessibilityController =
        VirtualDisplayAccessibilityController(
            displayId = displayId,
            generation = generation,
            expectedPackageName = packageName,
            isGenerationValid = { isGenerationValid },
            displayBoundsProvider = { Rect(0, 0, width, height) },
            motionInjector = { event -> injectMotion(event) },
            keyInjector = { event -> injectKey(event) },
            windowsProvider = windowsProvider,
        )

    internal val transportName: String get() = bridge.transportName

    internal fun probeTransportAlive(): Boolean? = bridge.probeTransportAlive()

    internal fun interruptTransportForProbe(): Boolean =
        packageName.endsWith(AmberDisplayUserService.PROBE_TARGET_SUFFIX) && bridge.interruptTransportForProbe()

    override suspend fun launchTarget(): Boolean {
        if (!isGenerationValid || displayId <= Display.DEFAULT_DISPLAY || packageName.isBlank()) {
            return false
        }
        if (!packageName.endsWith(AmberDisplayUserService.PROBE_TARGET_SUFFIX)) {
            mainDisplayLaunchConflict()?.let { reason ->
                invalidate(reason)
                return false
            }
            if (autoMuteOnLaunch) {
                runCatching { setAudioMuted(true) }
            }
        }
        return runGuardedDispatch {
            bridge.launchOnDisplay(generation, displayId, packageName) == 0
        }
    }

    private fun mainDisplayLaunchConflict(): String? {
        val windows = runCatching { windowsProvider(Display.DEFAULT_DISPLAY) }.getOrDefault(emptyList())
        try {
            var observed = false
            for (window in windows) {
                if (window.displayId != Display.DEFAULT_DISPLAY ||
                    window.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                    !(window.isActive || window.isFocused)
                ) continue
                val root = window.root ?: return "main_display_unobservable"
                val foreground = try {
                    root.packageName?.toString()
                } finally {
                    runCatching { root.recycle() }
                }
                if (foreground.isNullOrBlank()) return "main_display_unobservable"
                if (foreground == packageName) return "target_already_foreground_on_main_display"
                observed = true
            }
            return if (observed) null else "main_display_unobservable"
        } finally {
            windows.forEach { window -> runCatching { window.recycle() } }
        }
    }

    fun injectMotion(event: MotionEvent): Boolean {
        val observedPackageName = controller.observedTargetPackage() ?: return false
        return runGuardedDispatch {
            bridge.injectMotion(generation, displayId, observedPackageName, event)
        }
    }

    internal fun pressBack(): Int {
        val observed = controller.observedTargetPackage() ?: return 0
        var result = 0
        val valid = runGuardedDispatch {
            result = bridge.pressBack(generation, displayId, observed)
            result != 0
        }
        return if (valid) result else 0
    }

    fun injectKey(event: KeyEvent): Boolean {
        val observedPackageName = controller.observedTargetPackage() ?: return false
        return runGuardedDispatch {
            bridge.injectKey(generation, displayId, observedPackageName, event)
        }
    }

    /**
     * Turns off the primary physical display hardware (`POWER_MODE_OFF`) while keeping the
     * virtual display logically active. Never bypasses a locked Keyguard and degrades gracefully
     * (keeping the main screen on) if unsupported or rejected.
     */
    fun enableMainDisplayPowerOff(): Boolean? {
        if (!isGenerationValid) return null
        synchronized(displayPowerLock) {
            if (keepMainDisplayOn || userPaused || !generationValid.get() || closed.get()) return null
            if (_mainDisplayPoweredOff.value) return true
            val callerToken = Binder()
            val wakeLock = runCatching {
                screenOffWakeLockFactory { restoreMainDisplayPower("wake_lock_timeout") }
            }.getOrNull() ?: return false
            screenOffWakeLock = wakeLock
            val result = runCatching {
                bridge.setMainDisplayPowerOff(generation, powerOff = true, callerToken = callerToken)
            }.getOrDefault(AmberDisplayUserService.ERR_DISPLAY_POWER_UNSUPPORTED)
            if (result != 0) {
                releaseScreenOffWakeLockLocked()
                return false
            }
            _mainDisplayPoweredOff.value = true
        }
        return if (isGenerationValid && _mainDisplayPoweredOff.value) true else null
    }

    /**
     * Restores display power before releasing the wake lock and keeps this session in lit mode.
     */
    fun restoreMainDisplayPower(reason: String = "restore") = synchronized(displayPowerLock) {
        keepMainDisplayOn = true
        if (_mainDisplayPoweredOff.value) {
            val result = runCatching {
                bridge.setMainDisplayPowerOff(generation, powerOff = false, callerToken = null)
            }.getOrDefault(AmberDisplayUserService.ERR_DISPLAY_POWER_UNSUPPORTED)
            if (result == 0 || result == AmberDisplayUserService.ERR_STALE_GENERATION) {
                _mainDisplayPoweredOff.value = false
            } else {
                Log.w(TAG, "Unable to restore main display ($reason): $result")
            }
        }
        releaseScreenOffWakeLockLocked()
    }

    private fun releaseScreenOffWakeLockLocked() {
        val wakeLock = screenOffWakeLock ?: return
        screenOffWakeLock = null
        runCatching { wakeLock.close() }
    }

    /**
     * Toggles UID-scoped loopback audio muting for this virtual display's target package.
     * Remains active across [userPaused] and is released unconditionally in [teardownResources].
     */
    fun setAudioMuted(muted: Boolean): Boolean = synchronized(audioMuteLock) {
        if (!generationValid.get() || closed.get()) return false
        if (muted) {
            if (_audioMuted.value) return true
            val token = Binder()
            audioMuteCallerToken = token
            val result = runCatching {
                bridge.setVirtualAudioMuted(generation, muted = true, callerToken = token)
            }.getOrDefault(AmberDisplayUserService.ERR_AUDIO_MUTE_UNSUPPORTED)
            if (result == 0) {
                _audioMuted.value = true
                true
            } else {
                audioMuteCallerToken = null
                false
            }
        } else {
            if (!_audioMuted.value) {
                audioMuteCallerToken = null
                return true
            }
            val result = runCatching {
                bridge.setVirtualAudioMuted(generation, muted = false, callerToken = null)
            }.getOrDefault(AmberDisplayUserService.ERR_AUDIO_MUTE_UNSUPPORTED)
            if (result == 0 || result == AmberDisplayUserService.ERR_STALE_GENERATION) {
                _audioMuted.value = false
                audioMuteCallerToken = null
                true
            } else {
                Log.w(TAG, "Unable to unmute virtual audio: $result")
                false
            }
        }
    }

    private fun restoreAudioMute(reason: String) = synchronized(audioMuteLock) {
        if (_audioMuted.value) {
            runCatching {
                bridge.setVirtualAudioMuted(generation, muted = false, callerToken = null)
            }.onFailure {
                Log.w(TAG, "Unable to restore virtual audio ($reason)", it)
            }
        }
        _audioMuted.value = false
        audioMuteCallerToken = null
    }

    /**
     * Called when the display transport disconnects, the virtual display is removed, or its dimensions/rotation change.
     * Immediately invalidates `generation`; never replays or hot-downgrades to physical.
     */
    fun invalidate(reason: String, targetState: VirtualDisplaySessionState? = null) {
        val wasValid = generationValid.compareAndSet(true, false)
        invalidationReasonRef.compareAndSet(null, reason.ifBlank { "generation_invalidated" })
        controller.invalidateLatestSnapshot(invalidationReasonRef.get() ?: "generation_invalidated")
        if (!wasValid) return

        val nextState = targetState ?: if (inFlightDispatch.get()) {
            VirtualDisplaySessionState.OUTCOME_UNKNOWN
        } else {
            VirtualDisplaySessionState.SAFE_PAUSED
        }
        if (_state.value != VirtualDisplaySessionState.CLOSED) {
            _state.value = nextState
        }
        teardownResources(reason)
    }

    /**
     * Called when an all-black/blank or sensitive context makes the virtual screen unobservable (R3 L6).
     * Immediately halts observation & input and clears resources.
     */
    suspend fun markUnobservable(reason: String) {
        invalidate(reason, targetState = VirtualDisplaySessionState.UNOBSERVABLE)
        teardownResources(reason)
    }

    override suspend fun close(reason: String) {
        invalidate(reason, targetState = VirtualDisplaySessionState.CLOSED)
        _state.value = VirtualDisplaySessionState.CLOSED
        teardownResources(reason)
    }

    private fun teardownResources(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        restoreMainDisplayPower(reason)
        restoreAudioMute(reason)
        runCatching { displayWatcherCloser?.close() }
        runCatching { bridge.release(generation, reason) }
        runCatching { frameSource.close() }
        runCatching { bridge.disconnect() }
    }

    private inline fun runGuardedDispatch(block: () -> Boolean): Boolean {
        if (!isGenerationValid) return false
        inFlightDispatch.set(true)
        return try {
            val result = block()
            // If disconnected mid-dispatch, never claim success cleanly without signaling unknown state.
            if (!isGenerationValid) {
                if (_state.value != VirtualDisplaySessionState.CLOSED &&
                    _state.value != VirtualDisplaySessionState.UNOBSERVABLE
                ) {
                    _state.value = VirtualDisplaySessionState.OUTCOME_UNKNOWN
                }
                false
            } else {
                result
            }
        } catch (t: Throwable) {
            invalidate("dispatch_exception:${t.javaClass.simpleName}", VirtualDisplaySessionState.OUTCOME_UNKNOWN)
            false
        } finally {
            inFlightDispatch.set(false)
        }
    }

    private companion object {
        const val TAG = "VirtualDisplaySession"
    }
}
