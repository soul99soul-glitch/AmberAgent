package app.amber.feature.macgateway

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import app.amber.agent.RouteActivity
import app.amber.core.automation.AmberAccessibilityService
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface WakeActivityOutcome {
    data class Success(
        val method: String,
        val routeLaunched: Boolean,
    ) : WakeActivityOutcome

    data class SecureLockBlocked(
        val keyguardSecure: Boolean,
        val deviceLocked: Boolean,
    ) : WakeActivityOutcome

    data class UnlockFailed(
        val error: String,
        val keyguardLocked: Boolean,
        val keyguardSecure: Boolean,
        val deviceLocked: Boolean,
    ) : WakeActivityOutcome
}

internal object WakeUnlockCoordinator {
    const val METHOD_ALREADY_UNLOCKED = "already_unlocked"
    const val METHOD_REQUEST_DISMISS_KEYGUARD = "request_dismiss_keyguard"
    const val METHOD_ACCESSIBILITY_SWIPE = "accessibility_swipe"

    private const val ACTIVITY_START_TIMEOUT_MS = 1_800L
    private const val ACTIVITY_RESULT_TIMEOUT_MS = 6_500L

    private val serialMutex = Mutex()
    private val requestLock = Any()

    @Volatile
    private var activeRequest: Request? = null

    internal data class Request(
        val requestId: String,
        val bringToForeground: Boolean,
        val started: CompletableDeferred<Unit> = CompletableDeferred(),
        val result: CompletableDeferred<WakeActivityOutcome> = CompletableDeferred(),
    )

    suspend fun <T> runSerialized(block: suspend () -> T): T = serialMutex.withLock { block() }

    internal fun claimStarted(requestId: String?): Request? = synchronized(requestLock) {
        val current = activeRequest ?: return null
        if (requestId.isNullOrBlank() || current.requestId != requestId) return null
        current.started.complete(Unit)
        current
    }

    internal fun clearIfMatches(request: Request) = synchronized(requestLock) {
        if (activeRequest === request) activeRequest = null
    }

    internal suspend fun launchWakeActivityAndAwait(
        context: Context,
        bringToForeground: Boolean,
    ): WakeActivityLaunchOutcome {
        val request = Request(
            requestId = UUID.randomUUID().toString(),
            bringToForeground = bringToForeground,
        )
        synchronized(requestLock) {
            activeRequest = request
        }
        return try {
            val launcherContext: Context = AmberAccessibilityService.getActiveService() ?: context
            val intent = Intent(launcherContext, WakeUnlockActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
                putExtra(WakeUnlockActivity.EXTRA_REQUEST_ID, request.requestId)
                putExtra(WakeUnlockActivity.EXTRA_BRING_TO_FOREGROUND, bringToForeground)
            }
            val startedLaunch = runCatching {
                launcherContext.startActivity(intent)
                true
            }.getOrDefault(false)
            if (!startedLaunch) {
                clearIfMatches(request)
                return WakeActivityLaunchOutcome.BlockedByBackgroundPolicy
            }

            val activityStarted = withTimeoutOrNull(ACTIVITY_START_TIMEOUT_MS) {
                request.started.await()
                true
            } ?: false
            if (!activityStarted) {
                clearIfMatches(request)
                return WakeActivityLaunchOutcome.BlockedByBackgroundPolicy
            }

            val outcome = withTimeoutOrNull(ACTIVITY_RESULT_TIMEOUT_MS) {
                request.result.await()
            } ?: WakeActivityOutcome.UnlockFailed(
                error = "keyguard_dismiss_timeout",
                keyguardLocked = true,
                keyguardSecure = false,
                deviceLocked = false,
            )
            WakeActivityLaunchOutcome.Completed(outcome)
        } finally {
            clearIfMatches(request)
        }
    }

    internal suspend fun performCenterSwipeUp(
        context: Context,
        service: AmberAccessibilityService,
    ): Boolean {
        val (width, height) = resolveDisplaySizePx(context)
        if (width <= 0 || height <= 0) return false
        val centerX = width * 0.5f
        val startY = height * 0.82f
        val endY = height * 0.22f
        return runCatching {
            service.swipe(
                fromX = centerX,
                fromY = startY,
                toX = centerX,
                toY = endY,
                durationMillis = 320L,
            )
        }.getOrDefault(false)
    }

    internal fun launchRouteActivity(context: Context): Boolean = runCatching {
        val intent = Intent(context, RouteActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
            )
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    internal suspend fun waitForKeyguardUnlocked(
        keyguard: KeyguardManager?,
        timeoutMs: Long,
        stepMs: Long = 80L,
    ): Boolean {
        if (keyguard == null) return true
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val locked = runCatching { keyguard.isKeyguardLocked }.getOrDefault(false)
            if (!locked) return true
            delay(stepMs)
        }
        return runCatching { !keyguard.isKeyguardLocked }.getOrDefault(false)
    }

    private fun resolveDisplaySizePx(context: Context): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = runCatching {
                context.getSystemService(WindowManager::class.java)?.currentWindowMetrics?.bounds
            }.getOrNull()
            if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width() to bounds.height()
            }
        }
        val metrics = context.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }
}

internal sealed interface WakeActivityLaunchOutcome {
    data object BlockedByBackgroundPolicy : WakeActivityLaunchOutcome
    data class Completed(val outcome: WakeActivityOutcome) : WakeActivityLaunchOutcome
}

/**
 * Transient, zero-UI translucent activity used exclusively by `device_wake` to turn on the screen
 * and dismiss a non-secure (no PIN/pattern/password/biometric) swipe lockscreen.
 */
class WakeUnlockActivity : Activity() {
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var currentRequest: WakeUnlockCoordinator.Request? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransitions()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }

        val requestId = intent?.getStringExtra(EXTRA_REQUEST_ID)
        val request = WakeUnlockCoordinator.claimStarted(requestId)
        if (request == null) {
            finishNoAnim()
            return
        }
        currentRequest = request

        activityScope.launch {
            try {
                handleWakeRequest(request)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                val keyguard = getSystemService(KeyguardManager::class.java)
                completeAndFinish(
                    request,
                    WakeActivityOutcome.UnlockFailed(
                        error = "wake_unlock_failed",
                        keyguardLocked = runCatching { keyguard?.isKeyguardLocked == true }.getOrDefault(true),
                        keyguardSecure = runCatching { keyguard?.isKeyguardSecure == true }.getOrDefault(false),
                        deviceLocked = runCatching { keyguard?.isDeviceLocked == true }.getOrDefault(false),
                    ),
                )
            }
        }
    }

    override fun onDestroy() {
        currentRequest?.let { request ->
            if (!request.result.isCompleted) {
                val keyguard = getSystemService(KeyguardManager::class.java)
                request.result.complete(
                    WakeActivityOutcome.UnlockFailed(
                        error = "wake_activity_destroyed",
                        keyguardLocked = runCatching { keyguard?.isKeyguardLocked == true }.getOrDefault(true),
                        keyguardSecure = runCatching { keyguard?.isKeyguardSecure == true }.getOrDefault(false),
                        deviceLocked = runCatching { keyguard?.isDeviceLocked == true }.getOrDefault(false),
                    ),
                )
            }
            WakeUnlockCoordinator.clearIfMatches(request)
        }
        activityScope.cancel()
        super.onDestroy()
    }

    private suspend fun handleWakeRequest(request: WakeUnlockCoordinator.Request) {
        val keyguard = getSystemService(KeyguardManager::class.java)
        val initialSecure = runCatching { keyguard?.isKeyguardSecure == true }.getOrDefault(false)
        val initialDeviceLocked = runCatching { keyguard?.isDeviceLocked == true }.getOrDefault(false)
        if (initialSecure || initialDeviceLocked) {
            completeAndFinish(request, WakeActivityOutcome.SecureLockBlocked(initialSecure, initialDeviceLocked))
            return
        }

        val initialKeyguardLocked = runCatching { keyguard?.isKeyguardLocked == true }.getOrDefault(false)
        val method: String = if (!initialKeyguardLocked) {
            WakeUnlockCoordinator.METHOD_ALREADY_UNLOCKED
        } else {
            val dismissOutcome = requestDismissKeyguard(keyguard)
            val unlockedByKeyguard = if (dismissOutcome == "succeeded") {
                WakeUnlockCoordinator.waitForKeyguardUnlocked(keyguard, timeoutMs = 500L, stepMs = 50L)
            } else {
                runCatching { keyguard?.isKeyguardLocked == false }.getOrDefault(false)
            }

            val afterDismissSecure = runCatching { keyguard?.isKeyguardSecure == true }.getOrDefault(false)
            val afterDismissDeviceLocked = runCatching { keyguard?.isDeviceLocked == true }.getOrDefault(false)
            if (afterDismissSecure || afterDismissDeviceLocked) {
                completeAndFinish(
                    request,
                    WakeActivityOutcome.SecureLockBlocked(afterDismissSecure, afterDismissDeviceLocked),
                )
                return
            }

            if (unlockedByKeyguard) {
                WakeUnlockCoordinator.METHOD_REQUEST_DISMISS_KEYGUARD
            } else {
                val service = AmberAccessibilityService.getActiveService()
                val unlockedBySwipe = if (service != null) {
                    WakeUnlockCoordinator.performCenterSwipeUp(this, service)
                    WakeUnlockCoordinator.waitForKeyguardUnlocked(keyguard, timeoutMs = 1_200L, stepMs = 100L)
                } else {
                    false
                }

                val afterSwipeSecure = runCatching { keyguard?.isKeyguardSecure == true }.getOrDefault(false)
                val afterSwipeDeviceLocked = runCatching { keyguard?.isDeviceLocked == true }.getOrDefault(false)
                if (afterSwipeSecure || afterSwipeDeviceLocked) {
                    completeAndFinish(
                        request,
                        WakeActivityOutcome.SecureLockBlocked(afterSwipeSecure, afterSwipeDeviceLocked),
                    )
                    return
                }

                if (unlockedBySwipe) {
                    WakeUnlockCoordinator.METHOD_ACCESSIBILITY_SWIPE
                } else {
                    completeAndFinish(
                        request,
                        WakeActivityOutcome.UnlockFailed(
                            error = "keyguard_dismiss_failed",
                            keyguardLocked = runCatching { keyguard?.isKeyguardLocked == true }.getOrDefault(true),
                            keyguardSecure = afterSwipeSecure,
                            deviceLocked = afterSwipeDeviceLocked,
                        ),
                    )
                    return
                }
            }
        }

        val routeLaunched = if (request.bringToForeground) {
            WakeUnlockCoordinator.launchRouteActivity(this)
        } else {
            false
        }
        completeAndFinish(request, WakeActivityOutcome.Success(method = method, routeLaunched = routeLaunched))
    }

    private suspend fun requestDismissKeyguard(keyguard: KeyguardManager?): String {
        if (keyguard == null) return "succeeded"
        return withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine<String> { cont ->
                val invoked = runCatching {
                    keyguard.requestDismissKeyguard(
                        this@WakeUnlockActivity,
                        object : KeyguardManager.KeyguardDismissCallback() {
                            override fun onDismissSucceeded() {
                                if (cont.isActive) cont.resume("succeeded")
                            }

                            override fun onDismissCancelled() {
                                if (cont.isActive) cont.resume("cancelled")
                            }

                            override fun onDismissError() {
                                if (cont.isActive) cont.resume("error")
                            }
                        },
                    )
                    true
                }.getOrDefault(false)
                if (!invoked && cont.isActive) cont.resume("error")
            }
        } ?: "timeout"
    }

    private fun completeAndFinish(request: WakeUnlockCoordinator.Request, outcome: WakeActivityOutcome) {
        request.result.complete(outcome)
        WakeUnlockCoordinator.clearIfMatches(request)
        finishNoAnim()
    }

    private fun finishNoAnim() {
        if (!isFinishing) {
            finish()
        }
        disableTransitions()
    }

    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
            }
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val EXTRA_REQUEST_ID = "amber.wake_unlock.request_id"
        const val EXTRA_BRING_TO_FOREGROUND = "amber.wake_unlock.bring_to_foreground"
    }
}
