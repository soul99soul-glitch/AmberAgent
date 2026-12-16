package app.amber.core.automation.display

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.system.Os
import android.util.Log
import android.view.Display
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.Keep
import kotlin.system.exitProcess

/**
 * Shizuku UserService running in the privileged shell process (UID 2000 ONLY).
 *
 * Security & isolation invariants:
 * - Rejects any process UID != 2000 (root UID 0 and ordinary app UIDs are both denied).
 * - Requires API 34+ and ALL mandatory virtual display flags:
 *   PUBLIC | OWN_CONTENT_ONLY | DESTROY_CONTENT_ON_REMOVAL, plus a trusted display with
 *   independent focus that cannot steal the top focus from Display 0.
 *   Never uses AUTO_MIRROR or SECURE, and never silently downgrades any required flag.
 * - Rejects DEFAULT_DISPLAY (0) for any launch or input injection.
 * - Verifies setDisplayId(displayId) via immediate reflective getDisplayId() readback before
 *   every single MotionEvent and KeyEvent injection; mismatch immediately aborts injection.
 * - Only accepts typed package names (or the hardcoded internal isolation probe target token);
 *   exposes no shell execution, arbitrary Intent, or URI routing.
 */
@Keep
class AmberDisplayUserService internal constructor(
    private val backend: DisplayServiceBackend,
    private val onDestroyProcess: () -> Unit,
) : IAmberDisplayService.Stub() {

    @Keep
    constructor() : this(
        backend = AndroidDisplayServiceBackend(context = null),
        onDestroyProcess = { exitProcess(0) },
    )

    @Keep
    constructor(context: Context) : this(
        backend = AndroidDisplayServiceBackend(context = context),
        onDestroyProcess = { exitProcess(0) },
    )

    private val lock = Any()
    private var activeDisplay: ActiveVirtualDisplay? = null
    private var destroyed: Boolean = false
    private var screenOffLease: ScreenOffLease? = null
    private var audioMuteLease: AudioMuteLease? = null

    private data class ScreenOffLease(
        val generation: Long,
        val token: IBinder,
        val recipient: IBinder.DeathRecipient,
    )

    private data class AudioMuteLease(
        val generation: Long,
        val packageName: String,
        val token: IBinder,
        val recipient: IBinder.DeathRecipient,
    )

    private data class ActiveVirtualDisplay(
        val runId: String,
        val generation: Long,
        val displayId: Int,
        val handle: VirtualDisplayHandle,
        val authorizedPackageName: String,
        var launched: Boolean = false,
    )

    override fun uid(): Int = backend.uid()

    override fun capabilities(): Bundle {
        val caps = backend.probeCapabilities()
        return Bundle().apply {
            putInt(CAP_API_LEVEL, caps.apiLevel)
            putInt(CAP_UID, caps.uid)
            putBoolean(CAP_OWN_FOCUS, caps.ownFocus)
            putBoolean(CAP_DESTROY_CONTENT_ON_REMOVAL, caps.destroyContentOnRemoval)
            putBoolean(CAP_TRUSTED, caps.trusted)
            putBoolean(CAP_SECONDARY_ACTIVITIES, caps.secondaryActivities)
        }
    }

    override fun createDisplay(
        runId: String?,
        authorizedPackageName: String?,
        generation: Long,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface?,
    ): Int = synchronized(lock) {
        if (destroyed) return ERR_DESTROYED
        if (backend.uid() != SHELL_UID) {
            Log.w(TAG, "Refusing createDisplay: uid=${backend.uid()} != $SHELL_UID")
            return ERR_INVALID_UID
        }
        val caps = backend.probeCapabilities()
        if (caps.apiLevel < MIN_API_LEVEL) {
            return ERR_API_UNSUPPORTED
        }
        if (runId.isNullOrBlank() || generation <= 0L || width <= 0 || height <= 0 || dpi <= 0 || surface == null || !surface.isValid) {
            return ERR_INVALID_ARGS
        }
        if (authorizedPackageName == null || !isAllowedLaunchTarget(authorizedPackageName)) {
            return ERR_INVALID_PACKAGE
        }
        if (!caps.secondaryActivities) {
            return ERR_NO_SECONDARY_ACTIVITIES
        }
        val resolvedFlags = backend.resolveVirtualDisplayFlags()
        val ownFocusFlag = resolvedFlags.ownFocusFlag
        val destroyContentFlag = resolvedFlags.destroyContentOnRemovalFlag
        val trustedFlag = resolvedFlags.trustedFlag
        val keepTopFocusFlag = resolvedFlags.stealTopFocusDisabledFlag
        if (ownFocusFlag == null || destroyContentFlag == null || trustedFlag == null || keepTopFocusFlag == null) {
            return ERR_MISSING_REQUIRED_FLAG
        }

        val requiredFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            ownFocusFlag or
            destroyContentFlag or trustedFlag or keepTopFocusFlag

        // Hard guard: AUTO_MIRROR and SECURE must never be set.
        if ((requiredFlags and FORBIDDEN_FLAGS_MASK) != 0) {
            return ERR_FORBIDDEN_FLAG
        }

        releaseActiveLocked("replaced_by_new_display")
        if (screenOffLease != null) return ERR_DISPLAY_POWER_UNSUPPORTED

        // Android strips OWN_FOCUS from an untrusted display.
        val created = backend.createVirtualDisplay("amber_vd_${generation}", width, height, dpi, surface, requiredFlags)

        return when (created) {
            is CreateDisplayBackendResult.Created -> {
                val displayId = created.handle.displayId
                if (displayId <= Display.DEFAULT_DISPLAY) {
                    Log.w(TAG, "Created virtual display has invalid displayId=$displayId")
                    runCatching { created.handle.release() }
                    ERR_INVALID_DISPLAY_ID
                } else {
                    activeDisplay = ActiveVirtualDisplay(
                        runId = runId,
                        generation = generation,
                        displayId = displayId,
                        handle = created.handle,
                        authorizedPackageName = authorizedPackageName,
                    )
                    displayId
                }
            }
            is CreateDisplayBackendResult.FlagRejected -> {
                Log.w(TAG, "createVirtualDisplay rejected required flags=$requiredFlags: ${created.detail}")
                ERR_FLAG_REJECTED
            }
            is CreateDisplayBackendResult.Failed -> {
                Log.w(TAG, "createVirtualDisplay failed: ${created.detail}")
                ERR_CREATE_FAILED
            }
        }
    }

    override fun launchOnDisplay(generation: Long, displayId: Int, packageName: String?): Int = synchronized(lock) {
        if (destroyed) return ERR_DESTROYED
        if (backend.uid() != SHELL_UID) return ERR_INVALID_UID
        if (displayId <= Display.DEFAULT_DISPLAY) return ERR_INVALID_DISPLAY_ID
        val active = activeDisplay ?: return ERR_STALE_GENERATION
        if (active.generation != generation || active.displayId != displayId) {
            return ERR_STALE_GENERATION
        }
        val target = packageName.orEmpty()
        if (target.isEmpty() || !isAllowedLaunchTarget(target)) {
            return ERR_INVALID_PACKAGE
        }
        if (target != active.authorizedPackageName) {
            return ERR_PACKAGE_MISMATCH
        }
        active.launched = backend.launchPackageOnDisplay(displayId, target)
        if (active.launched) {
            0
        } else {
            ERR_LAUNCH_FAILED
        }
    }

    override fun injectMotion(generation: Long, displayId: Int, observedPackageName: String?, event: MotionEvent?): Boolean {
        if (event == null) return false
        return injectInputInternal(generation, displayId, observedPackageName, event)
    }

    override fun injectKey(generation: Long, displayId: Int, observedPackageName: String?, event: KeyEvent?): Boolean {
        if (event == null) return false
        return injectKeyResult(generation, displayId, observedPackageName, event) == 1
    }

    override fun pressBack(generation: Long, displayId: Int, observedPackageName: String?): Int = synchronized(lock) {
        val time = android.os.SystemClock.uptimeMillis()
        val down = KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0)
        val result = injectKeyResult(generation, displayId, observedPackageName, down)
        if (result != 1) return result
        injectKeyResult(generation, displayId, observedPackageName, KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
    }

    private fun injectKeyResult(generation: Long, displayId: Int, observedPackageName: String?, event: KeyEvent): Int =
        synchronized(lock) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
                val active = activeDisplay ?: return 0
                if (displayId <= 0 || backend.uid() != SHELL_UID || active.displayId != displayId ||
                    active.generation != generation || destroyed || !active.launched ||
                    observedPackageName != active.authorizedPackageName.removeSuffix(PROBE_TARGET_SUFFIX)
                ) return 0
                when (backend.atTaskRoot(displayId)) {
                    true -> return BACK_AT_ROOT
                    null -> return 0
                    false -> Unit
                }
            }
            if (injectInputInternal(generation, displayId, observedPackageName, event)) 1 else 0
        }

    private fun injectInputInternal(generation: Long, displayId: Int, observedPackageName: String?, event: InputEvent): Boolean = synchronized(lock) {
        if (destroyed) return false
        if (backend.uid() != SHELL_UID) return false
        if (displayId <= Display.DEFAULT_DISPLAY) return false
        val active = activeDisplay ?: return false
        if (active.generation != generation || active.displayId != displayId) {
            return false
        }
        val target = active.authorizedPackageName
        // The non-exported probe Activity can also be launched by its own app UID.
        if (!active.launched && target != probeTargetToken(app.amber.agent.BuildConfig.APPLICATION_ID)) return false
        if (observedPackageName != target.removeSuffix(PROBE_TARGET_SUFFIX)) return false
        // Mandatory setDisplayId + immediate readback verification before injection.
        val verifiedDisplayId = backend.setAndReadBackDisplayId(event, displayId)
        if (verifiedDisplayId != displayId || verifiedDisplayId <= Display.DEFAULT_DISPLAY) {
            Log.w(TAG, "Aborting input injection: displayId readback mismatch expected=$displayId actual=$verifiedDisplayId")
            return false
        }
        return backend.injectInputEvent(event)
    }

    override fun setMainDisplayPowerOff(generation: Long, powerOff: Boolean, callerToken: IBinder?): Int = synchronized(lock) {
        if (backend.uid() != SHELL_UID) return ERR_INVALID_UID
        if (destroyed) return ERR_DESTROYED
        val active = activeDisplay
        val lease = screenOffLease
        if (lease != null && lease.generation != generation) return ERR_STALE_GENERATION
        if (active != null && active.generation != generation) return ERR_STALE_GENERATION
        if (!powerOff) {
            return if (restoreMainDisplayPowerLocked("explicit_restore")) 0 else ERR_DISPLAY_POWER_UNSUPPORTED
        }
        if (active == null) return ERR_STALE_GENERATION
        if (callerToken == null || lease != null) return ERR_DISPLAY_POWER_UNSUPPORTED

        val recipient = object : IBinder.DeathRecipient {
            override fun binderDied() {
                synchronized(lock) {
                    if (screenOffLease?.recipient === this) {
                        restoreMainDisplayPowerLocked("caller_binder_died")
                    }
                }
            }
        }
        try {
            callerToken.linkToDeath(recipient, 0)
        } catch (e: Exception) {
            Log.w(TAG, "Display power caller unavailable", e)
            return ERR_DISPLAY_POWER_UNSUPPORTED
        }
        screenOffLease = ScreenOffLease(generation, callerToken, recipient)
        if (setPhysicalPowerMode(true, "enable")) return 0
        clearScreenOffLeaseLocked()
        return ERR_DISPLAY_POWER_UNSUPPORTED
    }

    override fun setVirtualAudioMuted(generation: Long, muted: Boolean, callerToken: IBinder?): Int = synchronized(lock) {
        if (backend.uid() != SHELL_UID) return ERR_INVALID_UID
        if (destroyed) return ERR_DESTROYED
        val active = activeDisplay
        val lease = audioMuteLease
        if (lease != null && lease.generation != generation) return ERR_STALE_GENERATION
        if (active != null && active.generation != generation) return ERR_STALE_GENERATION
        if (!muted) {
            if (lease == null) return 0
            return if (restoreAudioMuteLocked("explicit_unmute", forceClearOnFailure = false)) 0 else ERR_AUDIO_MUTE_UNSUPPORTED
        }
        if (active == null) return ERR_STALE_GENERATION
        if (lease != null) return 0
        if (callerToken == null) return ERR_AUDIO_MUTE_UNSUPPORTED

        val targetPackage = active.authorizedPackageName.removeSuffix(PROBE_TARGET_SUFFIX)
        val recipient = object : IBinder.DeathRecipient {
            override fun binderDied() {
                synchronized(lock) {
                    if (audioMuteLease?.recipient === this) {
                        restoreAudioMuteLocked("caller_binder_died", forceClearOnFailure = true)
                    }
                }
            }
        }
        try {
            callerToken.linkToDeath(recipient, 0)
        } catch (e: Exception) {
            Log.w(TAG, "Audio mute caller unavailable", e)
            return ERR_AUDIO_MUTE_UNSUPPORTED
        }
        audioMuteLease = AudioMuteLease(generation, targetPackage, callerToken, recipient)
        if (setPackageAudioMutedSafe(targetPackage, true, "enable")) return 0
        clearAudioMuteLeaseLocked()
        return ERR_AUDIO_MUTE_UNSUPPORTED
    }

    override fun release(generation: Long, reason: String?) {
        synchronized(lock) {
            val active = activeDisplay
            if (active != null && active.generation == generation) {
                releaseActiveLocked(reason.orEmpty())
            } else if (active == null) {
                if (screenOffLease?.generation == generation) {
                    restoreMainDisplayPowerLocked(reason.orEmpty())
                }
                if (audioMuteLease?.generation == generation) {
                    restoreAudioMuteLocked(reason.orEmpty(), forceClearOnFailure = true)
                }
            }
        }
    }

    override fun destroy() {
        synchronized(lock) {
            destroyed = true
            releaseActiveLocked("service_destroy")
        }
        onDestroyProcess()
    }

    private fun releaseActiveLocked(reason: String) {
        restoreMainDisplayPowerLocked(reason)
        restoreAudioMuteLocked(reason, forceClearOnFailure = true)
        val active = activeDisplay ?: return
        activeDisplay = null
        if (active.displayId > Display.DEFAULT_DISPLAY) {
            runCatching { backend.removeTasksOnDisplay(active.displayId) }
                .onFailure { Log.w(TAG, "Failed removing tasks on virtual display ${active.displayId} ($reason)", it) }
        }
        runCatching { active.handle.release() }
            .onFailure { Log.w(TAG, "Failed releasing virtual display ${active.displayId} ($reason)", it) }
    }

    private fun clearScreenOffLeaseLocked() {
        val lease = screenOffLease ?: return
        screenOffLease = null
        runCatching { lease.token.unlinkToDeath(lease.recipient, 0) }
    }

    private fun clearAudioMuteLeaseLocked() {
        val lease = audioMuteLease ?: return
        audioMuteLease = null
        runCatching { lease.token.unlinkToDeath(lease.recipient, 0) }
    }

    private fun restoreAudioMuteLocked(reason: String, forceClearOnFailure: Boolean): Boolean {
        val lease = audioMuteLease ?: return true
        repeat(2) {
            if (setPackageAudioMutedSafe(lease.packageName, false, reason)) {
                clearAudioMuteLeaseLocked()
                return true
            }
        }
        if (forceClearOnFailure) {
            // Audio cleanup failure must never leak a stale lease or block subsequent createDisplay calls.
            clearAudioMuteLeaseLocked()
        }
        return false
    }

    private fun setPackageAudioMutedSafe(packageName: String, muted: Boolean, reason: String): Boolean =
        runCatching { backend.setPackageAudioMuted(packageName, muted) }
            .onFailure { Log.w(TAG, "Setting virtual audio muted=$muted for $packageName failed ($reason)", it) }
            .getOrDefault(false)

    private fun restoreMainDisplayPowerLocked(reason: String): Boolean {
        if (screenOffLease == null) return true
        repeat(2) {
            if (setPhysicalPowerMode(false, reason)) {
                clearScreenOffLeaseLocked()
                return true
            }
        }
        return false
    }

    private fun setPhysicalPowerMode(powerOff: Boolean, reason: String): Boolean =
        runCatching { backend.setPrimaryPhysicalDisplayPowerMode(powerOff) }
            .onFailure { Log.w(TAG, "Setting main display powerOff=$powerOff failed ($reason)", it) }
            .getOrDefault(false)

    companion object {
        private const val TAG = "AmberDisplayUserService"
        const val BACK_AT_ROOT = 2
        const val SHELL_UID = 2000
        const val MIN_API_LEVEL = 34
        const val DEFAULT_WIDTH = 720
        const val DEFAULT_HEIGHT = 1280
        const val DEFAULT_DPI = 320
        const val FOLDABLE_DOCKED_WIDTH = 720
        const val FOLDABLE_DOCKED_HEIGHT = 1008
        const val FOLDABLE_DOCKED_DPI = 320

        const val CAP_API_LEVEL = "apiLevel"
        const val CAP_UID = "uid"
        const val CAP_OWN_FOCUS = "ownFocus"
        const val CAP_DESTROY_CONTENT_ON_REMOVAL = "destroyContentOnRemoval"
        const val CAP_TRUSTED = "trusted"
        const val CAP_SECONDARY_ACTIVITIES = "secondaryActivities"

        const val PROBE_TARGET_SUFFIX = ":isolation_probe_target"

        const val ERR_INVALID_UID = -1
        const val ERR_API_UNSUPPORTED = -2
        const val ERR_INVALID_ARGS = -3
        const val ERR_NO_SECONDARY_ACTIVITIES = -4
        const val ERR_MISSING_REQUIRED_FLAG = -5
        const val ERR_FLAG_REJECTED = -6
        const val ERR_INVALID_DISPLAY_ID = -7
        const val ERR_CREATE_FAILED = -8
        const val ERR_FORBIDDEN_FLAG = -9
        const val ERR_STALE_GENERATION = -10
        const val ERR_INVALID_PACKAGE = -11
        const val ERR_LAUNCH_FAILED = -12
        const val ERR_PACKAGE_MISMATCH = -13
        const val ERR_DESTROYED = -14
        const val ERR_DISPLAY_POWER_UNSUPPORTED = -15
        const val ERR_AUDIO_MUTE_UNSUPPORTED = -16

        private const val FORBIDDEN_FLAGS_MASK =
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE

        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

        fun probeTargetToken(appPackageName: String): String = "$appPackageName$PROBE_TARGET_SUFFIX"

        internal fun isAllowedLaunchTarget(target: String): Boolean {
            return PACKAGE_NAME_REGEX.matches(target) || target == probeTargetToken(app.amber.agent.BuildConfig.APPLICATION_ID)
        }

        fun describeError(code: Int): String = when (code) {
            ERR_INVALID_UID -> "invalid_uid_not_shell_2000"
            ERR_API_UNSUPPORTED -> "api_below_34"
            ERR_INVALID_ARGS -> "invalid_display_arguments"
            ERR_NO_SECONDARY_ACTIVITIES -> "secondary_activities_unsupported"
            ERR_MISSING_REQUIRED_FLAG -> "missing_required_display_flag"
            ERR_FLAG_REJECTED -> "display_flag_rejected"
            ERR_INVALID_DISPLAY_ID -> "invalid_display_id"
            ERR_CREATE_FAILED -> "virtual_display_create_failed"
            ERR_FORBIDDEN_FLAG -> "forbidden_display_flag"
            ERR_STALE_GENERATION -> "stale_generation"
            ERR_INVALID_PACKAGE -> "invalid_package_name"
            ERR_LAUNCH_FAILED -> "launch_on_display_failed"
            ERR_PACKAGE_MISMATCH -> "package_mismatch_for_generation"
            ERR_DESTROYED -> "user_service_destroyed"
            ERR_DISPLAY_POWER_UNSUPPORTED -> "display_power_mode_unsupported"
            ERR_AUDIO_MUTE_UNSUPPORTED -> "virtual_audio_mute_unsupported"
            else -> "unknown_error_$code"
        }
    }
}

internal interface VirtualDisplayHandle {
    val displayId: Int
    fun release()
}

internal data class ResolvedDisplayFlags(
    val ownFocusFlag: Int?,
    val destroyContentOnRemovalFlag: Int?,
    val trustedFlag: Int?,
    val stealTopFocusDisabledFlag: Int?,
)

internal sealed interface CreateDisplayBackendResult {
    data class Created(val handle: VirtualDisplayHandle) : CreateDisplayBackendResult
    data class FlagRejected(val detail: String) : CreateDisplayBackendResult
    data class Failed(val detail: String) : CreateDisplayBackendResult
}

internal fun isTaskRoot(count: Int, top: ComponentName?, base: ComponentName?): Boolean? = when {
    count <= 1 -> true
    top == null || base == null -> null
    else -> top == base
}

internal interface DisplayServiceBackend {
    fun uid(): Int
    fun probeCapabilities(): DisplayCapabilities
    fun resolveVirtualDisplayFlags(): ResolvedDisplayFlags
    fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int,
    ): CreateDisplayBackendResult

    fun launchPackageOnDisplay(displayId: Int, target: String): Boolean
    fun atTaskRoot(displayId: Int): Boolean?
    fun removeTasksOnDisplay(displayId: Int) {}
    fun setAndReadBackDisplayId(event: InputEvent, displayId: Int): Int?
    fun injectInputEvent(event: InputEvent): Boolean
    fun setPrimaryPhysicalDisplayPowerMode(powerOff: Boolean): Boolean = false
    fun setPackageAudioMuted(packageName: String, muted: Boolean): Boolean = false
}

/**
 * Production backend executed exclusively inside the Shizuku UID 2000 UserService process.
 * Hidden API reflection stays strictly inside this UserService process — never in the app process.
 */
internal class AndroidDisplayServiceBackend(
    private val context: Context?,
) : DisplayServiceBackend {

    private val resolvedContext: Context? by lazy {
        resolveShellContext(
            base = context ?: resolveSystemContextReflectively(),
            uid = uid(),
        )
    }

    override fun uid(): Int = Os.getuid()

    override fun probeCapabilities(): DisplayCapabilities {
        val flags = resolveVirtualDisplayFlags()
        val apiLevel = Build.VERSION.SDK_INT
        val secondaryActivities = runCatching {
            resolvedContext?.packageManager?.hasSystemFeature(
                PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS,
            ) == true
        }.onFailure { Log.w(TAG, "Secondary display capability lookup failed", it) }.getOrDefault(false)
        return DisplayCapabilities(
            apiLevel = apiLevel,
            uid = uid(),
            ownFocus = apiLevel >= AmberDisplayUserService.MIN_API_LEVEL && flags.ownFocusFlag != null,
            destroyContentOnRemoval = flags.destroyContentOnRemovalFlag != null,
            trusted = flags.trustedFlag != null,
            secondaryActivities = secondaryActivities,
        )
    }

    override fun resolveVirtualDisplayFlags(): ResolvedDisplayFlags = ResolvedDisplayFlags(
        ownFocusFlag = readDisplayManagerIntConstant("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS"),
        destroyContentOnRemovalFlag = readDisplayManagerIntConstant("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL"),
        trustedFlag = readDisplayManagerIntConstant("VIRTUAL_DISPLAY_FLAG_TRUSTED"),
        stealTopFocusDisabledFlag = readDisplayManagerIntConstant("VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED"),
    )

    override fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int,
    ): CreateDisplayBackendResult {
        return try {
            val dm = resolvedContext?.getSystemService(DisplayManager::class.java)
                ?: return CreateDisplayBackendResult.Failed("display_manager_unavailable")
            val vd: VirtualDisplay = dm.createVirtualDisplay(name, width, height, dpi, surface, flags)
                ?: return CreateDisplayBackendResult.Failed("create_virtual_display_returned_null")
            val display = vd.display
            val focusFlags = listOf("FLAG_OWN_FOCUS", "FLAG_STEAL_TOP_FOCUS_DISABLED").map { name ->
                runCatching { Display::class.java.getField(name).getInt(null) }.getOrNull()
            }
            if (display == null || focusFlags.any { it == null || (display.flags and it) == 0 }) {
                Log.w(TAG, "Missing effective focus flags on created display: actual=${display?.flags}, required=$focusFlags")
                vd.release()
                return CreateDisplayBackendResult.FlagRejected("effective_focus_flags_missing")
            }
            val displayId = display.displayId
            CreateDisplayBackendResult.Created(
                object : VirtualDisplayHandle {
                    override val displayId: Int = displayId
                    override fun release() {
                        vd.release()
                    }
                },
            )
        } catch (se: SecurityException) {
            CreateDisplayBackendResult.FlagRejected(se.toString())
        } catch (iae: IllegalArgumentException) {
            CreateDisplayBackendResult.FlagRejected(iae.toString())
        } catch (t: Throwable) {
            CreateDisplayBackendResult.Failed(t.toString())
        }
    }

    override fun launchPackageOnDisplay(displayId: Int, target: String): Boolean {
        val ctx = resolvedContext ?: run {
            Log.w(TAG, "launchPackageOnDisplay aborted: resolvedContext is null for target=$target display=$displayId")
            return false
        }
        val launchFlags = buildVirtualDisplayLaunchFlags()
        val intent = if (target.endsWith(AmberDisplayUserService.PROBE_TARGET_SUFFIX)) {
            val appPkg = target.removeSuffix(AmberDisplayUserService.PROBE_TARGET_SUFFIX)
            Intent().apply {
                component = ComponentName(appPkg, IsolationProbeTargetActivity::class.java.name)
                addFlags(launchFlags)
            }
        } else {
            ctx.packageManager.getLaunchIntentForPackage(target)?.apply {
                // Reusing a background task can move it off the main display and destroy it on release.
                // Exclude the virtual-display task from Recents so it never leaves duplicate app cards.
                addFlags(launchFlags)
            } ?: run {
                Log.w(TAG, "launchPackageOnDisplay aborted: no launch intent for target=$target display=$displayId")
                return false
            }
        }
        val optionsBundle = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        if (uid() == AmberDisplayUserService.SHELL_UID) {
            val binderResult = startActivityViaActivityTaskManager(ctx, intent, optionsBundle, displayId, target)
            if (binderResult != null) {
                return binderResult
            }
        }
        return runCatching {
            ctx.startActivity(intent, optionsBundle)
            true
        }.onFailure {
            Log.w(
                TAG,
                "launchPackageOnDisplay startActivity failed: target=$target display=$displayId opPkg=${ctx.opPackageName}",
                it,
            )
        }.getOrDefault(false)
    }

    /**
     * In a UID 2000 process bootstrapped via `ActivityThread.systemMain()` (no AMS-registered
     * `IApplicationThread`), `ContextImpl.startActivity()` passes a non-null unregistered caller
     * thread that `ActivityStarter` can reject with `START_PERMISSION_DENIED`. Invoking
     * `IActivityTaskManager.startActivityAsUser` directly with `caller = null` and
     * `callingPackage = "com.android.shell"` mirrors Android's own `am start --display` IPC
     * without spawning any shell subprocess.
     *
     * Returns `true`/`false` when the Binder call ran, or `null` only if the hidden method could
     * not be reflected so the caller may fall back to `Context.startActivity`.
     */
    private fun startActivityViaActivityTaskManager(
        ctx: Context,
        intent: Intent,
        optionsBundle: Bundle?,
        displayId: Int,
        target: String,
    ): Boolean? {
        val atm = runCatching {
            Class.forName("android.app.ActivityTaskManager")
                .getMethod("getService")
                .invoke(null)
        }.onFailure {
            Log.w(TAG, "ActivityTaskManager.getService lookup failed", it)
        }.getOrNull() ?: return null

        val startMethod = runCatching {
            val atmClass = Class.forName("android.app.IActivityTaskManager")
            val appThreadClass = Class.forName("android.app.IApplicationThread")
            val profilerInfoClass = Class.forName("android.app.ProfilerInfo")
            atmClass.getMethod(
                "startActivityAsUser",
                appThreadClass,
                String::class.java,
                String::class.java,
                Intent::class.java,
                String::class.java,
                android.os.IBinder::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                profilerInfoClass,
                Bundle::class.java,
                Int::class.javaPrimitiveType,
            )
        }.onFailure {
            Log.w(TAG, "IActivityTaskManager.startActivityAsUser lookup failed", it)
        }.getOrNull() ?: return null

        val userId = runCatching {
            Class.forName("android.app.ActivityManager")
                .getMethod("getCurrentUser")
                .invoke(null) as Int
        }.onFailure { Log.w(TAG, "Cannot resolve current Android user", it) }.getOrNull() ?: return false
        val resolvedType = runCatching { intent.resolveTypeIfNeeded(ctx.contentResolver) }.getOrNull()

        return runCatching {
            val resultCode = startMethod.invoke(
                atm,
                null,
                SHELL_PACKAGE,
                null,
                intent,
                resolvedType,
                null,
                null,
                0,
                0,
                null,
                optionsBundle,
                userId,
            ) as Int
            if (resultCode >= 0) {
                true
            } else {
                Log.w(
                    TAG,
                    "IActivityTaskManager.startActivityAsUser rejected: code=$resultCode target=$target display=$displayId userId=$userId",
                )
                false
            }
        }.onFailure {
            Log.w(TAG, "IActivityTaskManager.startActivityAsUser threw: target=$target display=$displayId", it)
        }.getOrDefault(false)
    }

    override fun atTaskRoot(displayId: Int): Boolean? = runCatching {
        val manager = Class.forName("android.app.ActivityTaskManager")
        val tasks = runCatching {
            val service = manager.getMethod("getService").invoke(null)
            Class.forName("android.app.IActivityTaskManager").getMethod(
                "getTasks", Integer.TYPE, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE, Integer.TYPE,
            ).invoke(service, 100, false, false, displayId) as List<*>
        }.getOrElse {
            val instance = manager.getMethod("getInstance").invoke(null)
            manager.getMethod("getTasks", Integer.TYPE).invoke(instance, 100) as List<*>
        }
        val top = tasks.filterIsInstance<android.app.ActivityManager.RunningTaskInfo>().firstOrNull {
            it.javaClass.getField("displayId").getInt(it) == displayId
        } ?: return@runCatching null
        isTaskRoot(top.numActivities, top.topActivity, top.baseActivity)
    }.getOrNull()

    override fun removeTasksOnDisplay(displayId: Int) {
        if (displayId <= Display.DEFAULT_DISPLAY || uid() != AmberDisplayUserService.SHELL_UID) return
        val atm = runCatching {
            Class.forName("android.app.ActivityTaskManager")
                .getMethod("getService")
                .invoke(null)
        }.onFailure {
            Log.w(TAG, "ActivityTaskManager.getService lookup failed during task cleanup", it)
        }.getOrNull() ?: return

        val atmClass = runCatching { Class.forName("android.app.IActivityTaskManager") }.getOrNull() ?: return
        val removeTaskMethod = runCatching {
            atmClass.getMethod("removeTask", Int::class.javaPrimitiveType)
        }.onFailure {
            Log.w(TAG, "IActivityTaskManager.removeTask lookup failed", it)
        }.getOrNull() ?: return

        val taskInfos = runCatching {
            val byDisplay = atmClass.getMethod("getAllRootTaskInfosOnDisplay", Int::class.javaPrimitiveType)
            @Suppress("UNCHECKED_CAST")
            byDisplay.invoke(atm, displayId) as? List<*>
        }.recoverCatching {
            val all = atmClass.getMethod("getAllRootTaskInfos")
            @Suppress("UNCHECKED_CAST")
            all.invoke(atm) as? List<*>
        }.getOrNull().orEmpty()

        val taskIds = linkedSetOf<Int>()
        for (info in taskInfos) {
            if (info == null) continue
            val infoDisplayId = runCatching { info.javaClass.getField("displayId").getInt(info) }.getOrNull()
            if (infoDisplayId != displayId) continue
            runCatching { info.javaClass.getField("childTaskIds").get(info) as? IntArray }
                .getOrNull()
                ?.forEach { childId -> if (childId > 0) taskIds += childId }
            val rootTaskId = runCatching { info.javaClass.getField("taskId").getInt(info) }.getOrNull()
            if (rootTaskId != null && rootTaskId > 0) {
                taskIds += rootTaskId
            }
        }
        for (taskId in taskIds) {
            runCatching { removeTaskMethod.invoke(atm, taskId) }
                .onFailure { Log.w(TAG, "removeTask($taskId) failed on virtual display $displayId", it) }
        }
    }

    override fun setAndReadBackDisplayId(event: InputEvent, displayId: Int): Int? = runCatching {
        val setMethod = InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        val getMethod = InputEvent::class.java.getMethod("getDisplayId")
        setMethod.invoke(event, displayId)
        getMethod.invoke(event) as Int
    }.onFailure { Log.w(TAG, "InputEvent display ID set/readback failed for display=$displayId", it) }.getOrNull()

    override fun injectInputEvent(event: InputEvent): Boolean = runCatching {
        val target = resolveInputManagerInstance() ?: return@runCatching false
        val injectMethod = target.javaClass.getMethod(
            "injectInputEvent",
            InputEvent::class.java,
            Int::class.javaPrimitiveType,
        )
        val accepted = injectMethod.invoke(target, event, INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT) as Boolean
        if (!accepted) Log.w(TAG, "injectInputEvent returned false")
        accepted
    }.onFailure { Log.w(TAG, "injectInputEvent failed", it) }.getOrDefault(false)

    private fun resolveInputManagerInstance(): Any? {
        runCatching {
            val globalClass = Class.forName("android.hardware.input.InputManagerGlobal")
            val getInstance = globalClass.getMethod("getInstance")
            checkNotNull(getInstance.invoke(null))
        }.onFailure { Log.d(TAG, "InputManagerGlobal.getInstance unavailable", it) }.getOrNull()?.let { return it }

        runCatching {
            val getInstance = InputManager::class.java.getMethod("getInstance")
            checkNotNull(getInstance.invoke(null))
        }.onFailure { Log.d(TAG, "InputManager.getInstance unavailable", it) }.getOrNull()?.let { return it }

        return runCatching {
            checkNotNull(resolvedContext?.getSystemService(InputManager::class.java)) { "InputManager service unavailable" }
        }.onFailure { Log.w(TAG, "All InputManager resolution paths failed", it) }.getOrNull()
    }

    private fun readDisplayManagerIntConstant(fieldName: String): Int? = runCatching {
        val field = DisplayManager::class.java.getDeclaredField(fieldName)
        field.isAccessible = true
        field.getInt(null)
    }.onFailure { Log.w(TAG, "Cannot resolve DisplayManager.$fieldName", it) }.getOrNull()

    private fun resolveSystemContextReflectively(): Context? = runCatching {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val current = activityThreadClass.getMethod("currentActivityThread").invoke(null)
            ?: checkNotNull(activityThreadClass.getMethod("systemMain").invoke(null)) { "ActivityThread.systemMain returned null" }
        activityThreadClass.getMethod("getSystemContext").invoke(current) as Context
    }.onFailure { Log.w(TAG, "ActivityThread system context lookup failed on SDK ${Build.VERSION.SDK_INT}", it) }.getOrNull()

    private val displayPowerLock = Any()
    private var displayControlLoaded = false
    private var cachedDisplayControlClass: Class<*>? = null
    private var poweredOffDisplayToken: IBinder? = null

    private val audioMuteLock = Any()
    private var mutedAudioPolicy: Any? = null
    private var mutedPackageName: String? = null

    override fun setPackageAudioMuted(packageName: String, muted: Boolean): Boolean = synchronized(audioMuteLock) {
        if (uid() != AmberDisplayUserService.SHELL_UID) return false
        val ctx = resolvedContext ?: return false
        val audioManager = ctx.getSystemService(AudioManager::class.java) ?: return false

        if (!muted) {
            return unregisterMutedAudioPolicyLocked(audioManager, packageName)
        }

        if (mutedAudioPolicy != null && mutedPackageName == packageName) return true
        if (mutedAudioPolicy != null) {
            unregisterMutedAudioPolicyLocked(audioManager, mutedPackageName.orEmpty())
        }

        val targetUid = runCatching {
            ctx.packageManager.getApplicationInfo(packageName, 0).uid
        }.onFailure {
            Log.w(TAG, "Cannot resolve UID for virtual audio mute package=$packageName", it)
        }.getOrNull() ?: return false
        if (targetUid <= 0 || targetUid == AmberDisplayUserService.SHELL_UID) return false

        return runCatching {
            val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val ruleMatchUid = ruleClass.getField("RULE_MATCH_UID").getInt(null)
            val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()
            ruleBuilderClass.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
                .invoke(ruleBuilder, ruleMatchUid, Integer.valueOf(targetUid))
            runCatching {
                ruleBuilderClass.getMethod("allowPrivilegedPlaybackCapture", Boolean::class.javaPrimitiveType)
                    .invoke(ruleBuilder, true)
            }
            runCatching {
                ruleBuilderClass.getMethod("voiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType)
                    .invoke(ruleBuilder, true)
            }
            val mixingRule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)

            val audioMixClass = Class.forName("android.media.audiopolicy.AudioMix")
            val audioMixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val routeFlagLoopBack = audioMixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48_000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val mixBuilder = audioMixBuilderClass.getConstructor(ruleClass).newInstance(mixingRule)
            audioMixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)
            audioMixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType)
                .invoke(mixBuilder, routeFlagLoopBack)
            val audioMix = audioMixBuilderClass.getMethod("build").invoke(mixBuilder)

            val audioPolicyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val audioPolicyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val policyBuilder = audioPolicyBuilderClass.getConstructor(Context::class.java).newInstance(ctx)
            audioPolicyBuilderClass.getMethod("addMix", audioMixClass).invoke(policyBuilder, audioMix)
            val policy = audioPolicyBuilderClass.getMethod("build").invoke(policyBuilder)

            val status = AudioManager::class.java.getMethod("registerAudioPolicy", audioPolicyClass)
                .invoke(audioManager, policy) as Int
            if (status == 0) {
                mutedAudioPolicy = policy
                mutedPackageName = packageName
                true
            } else {
                Log.w(TAG, "AudioManager.registerAudioPolicy returned status=$status for $packageName (uid=$targetUid)")
                false
            }
        }.onFailure {
            Log.w(TAG, "Reflective AudioPolicy loopback mute failed for $packageName", it)
        }.getOrDefault(false)
    }

    private fun unregisterMutedAudioPolicyLocked(audioManager: AudioManager, packageName: String): Boolean {
        val policy = mutedAudioPolicy ?: return true
        mutedAudioPolicy = null
        mutedPackageName = null
        return runCatching {
            val audioPolicyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            val asyncMethod = runCatching {
                AudioManager::class.java.getMethod("unregisterAudioPolicyAsync", audioPolicyClass)
            }.getOrNull()
            if (asyncMethod != null) {
                asyncMethod.invoke(audioManager, policy)
            } else {
                AudioManager::class.java.getMethod("unregisterAudioPolicy", audioPolicyClass)
                    .invoke(audioManager, policy)
            }
            true
        }.onFailure {
            Log.w(TAG, "AudioManager.unregisterAudioPolicyAsync failed for $packageName", it)
        }.getOrDefault(false)
    }

    override fun setPrimaryPhysicalDisplayPowerMode(powerOff: Boolean): Boolean = synchronized(displayPowerLock) {
        if (uid() != AmberDisplayUserService.SHELL_UID) return false
        val mode = if (powerOff) POWER_MODE_OFF else POWER_MODE_NORMAL
        runCatching {
            val token = (if (powerOff) resolvePrimaryPhysicalDisplayToken() else poweredOffDisplayToken)
                ?: return@runCatching !powerOff
            val surfaceControlClass = Class.forName("android.view.SurfaceControl")
            val setPowerMode = surfaceControlClass.getMethod(
                "setDisplayPowerMode",
                IBinder::class.java,
                Int::class.javaPrimitiveType,
            )
            if (powerOff && resolvedContext?.let(::isPhoneDisplayInputReady) != true) return@runCatching false
            setPowerMode.invoke(null, token, mode)
            // A fold or display change can change the default display during the run.
            poweredOffDisplayToken = if (powerOff) token else null
            true
        }.onFailure {
            Log.w(TAG, "SurfaceControl.setDisplayPowerMode($mode) failed", it)
        }.getOrDefault(false)
    }

    private fun resolvePrimaryPhysicalDisplayToken(): IBinder? {
        loadDisplayControlClassIfNeeded()?.let { dcClass ->
            runCatching {
                val ids = dcClass.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
                val primaryId = ids?.firstOrNull() ?: return@runCatching null
                dcClass.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                    .invoke(null, primaryId) as? IBinder
            }.onFailure {
                Log.w(TAG, "DisplayControl primary physical display token lookup failed", it)
            }.getOrNull()?.let { return it }
        }
        return runCatching {
            val scClass = Class.forName("android.view.SurfaceControl")
            val ids = scClass.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
            val primaryId = ids?.firstOrNull() ?: return@runCatching null
            scClass.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                .invoke(null, primaryId) as? IBinder
        }.onFailure {
            Log.w(TAG, "SurfaceControl primary physical display token lookup failed", it)
        }.getOrNull()
    }

    // Runs exclusively in the Shizuku UID 2000 shell UserService process (not the app process),
    // with runCatching fallback when services.jar / DisplayControl is unavailable.
    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun loadDisplayControlClassIfNeeded(): Class<*>? {
        if (displayControlLoaded) return cachedDisplayControlClass
        displayControlLoaded = true
        cachedDisplayControlClass = runCatching {
            val clfClass = Class.forName("com.android.internal.os.ClassLoaderFactory")
            val createClassLoader = clfClass.getDeclaredMethod(
                "createClassLoader",
                String::class.java,
                String::class.java,
                String::class.java,
                ClassLoader::class.java,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                String::class.java,
            )
            val classLoader = createClassLoader.invoke(
                null,
                "/system/framework/services.jar",
                null,
                null,
                ClassLoader.getSystemClassLoader(),
                0,
                true,
                null,
            ) as ClassLoader
            val dcClass = classLoader.loadClass("com.android.server.display.DisplayControl")
            loadAndroidServersNative(classLoader, dcClass)
            dcClass
        }.onFailure {
            Log.w(TAG, "Failed loading com.android.server.display.DisplayControl", it)
        }.getOrNull()
        return cachedDisplayControlClass
    }

    // Runs exclusively in the Shizuku UID 2000 shell UserService process to load libandroid_servers.so
    // for DisplayControl JNI bindings; callers wrap failures in runCatching.
    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun loadAndroidServersNative(classLoader: ClassLoader, targetClass: Class<*>) {
        val runtime = Runtime.getRuntime()
        val loadedViaTwoArg = runCatching {
            val loadLib = Runtime::class.java.getDeclaredMethod(
                "loadLibrary0",
                Class::class.java,
                String::class.java,
            )
            loadLib.isAccessible = true
            loadLib.invoke(runtime, targetClass, "android_servers")
            true
        }.getOrDefault(false)
        if (loadedViaTwoArg) return
        val loadLibThreeArg = Runtime::class.java.getDeclaredMethod(
            "loadLibrary0",
            ClassLoader::class.java,
            Class::class.java,
            String::class.java,
        )
        loadLibThreeArg.isAccessible = true
        loadLibThreeArg.invoke(runtime, classLoader, targetClass, "android_servers")
    }

    companion object {
        private const val TAG = "AmberDisplayUserService"
        internal const val SHELL_PACKAGE = "com.android.shell"
        private const val INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT = 1
        private const val POWER_MODE_OFF = 0
        private const val POWER_MODE_NORMAL = 2

        internal fun buildVirtualDisplayLaunchFlags(): Int =
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS

        /**
         * Ensures a UID 2000 process never uses `ActivityThread.getSystemContext()` (`opPackageName == "android"`)
         * when calling system services or starting activities, which `ActivityTaskManager` rejects with
         * `Permission Denial: package=android does not belong to uid=2000`.
         */
        internal fun resolveShellContext(base: Context?, uid: Int): Context? {
            if (base == null) return null
            if (uid != AmberDisplayUserService.SHELL_UID) return base
            val opPkg = runCatching { base.opPackageName }.getOrNull()
            if (opPkg == SHELL_PACKAGE) return base
            return runCatching {
                base.createPackageContext(SHELL_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
            }.onFailure {
                Log.w(TAG, "createPackageContext($SHELL_PACKAGE) failed from opPkg=$opPkg", it)
            }.getOrDefault(base)
        }
    }
}
