package app.amber.feature.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.amber.agent.R
import app.amber.agent.RouteActivity
import app.amber.agent.VOICE_CALL_NOTIFICATION_CHANNEL_ID
import org.koin.core.context.GlobalContext

data class VoiceCallKeepAliveNotificationState(
    val conversationId: String,
    val agentName: String,
    val phase: VoiceCallPhase,
    val isMuted: Boolean,
    val executionTargetLabel: String,
    val callStartedAtMillis: Long,
)

interface VoiceCallKeepAliveController {
    fun startOrUpdate(state: VoiceCallKeepAliveNotificationState): Boolean
    fun stop()
}

/**
 * Pure-Kotlin lifecycle & formatting policy for [VoiceCallForegroundService].
 */
object VoiceCallForegroundPolicy {
    fun shouldKeepAlive(phase: VoiceCallPhase): Boolean = phase.isActive

    fun resolveForegroundServiceTypeMask(
        sdkInt: Int,
        hasRecordAudioPermission: Boolean,
    ): Int = when {
        sdkInt >= Build.VERSION_CODES.R -> {
            if (hasRecordAudioPermission) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
        }
        sdkInt >= Build.VERSION_CODES.Q -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        else -> 0
    }

    fun shouldUpdateNotification(
        previous: VoiceCallKeepAliveNotificationState?,
        next: VoiceCallKeepAliveNotificationState,
    ): Boolean {
        if (previous == null) return true
        return previous.conversationId != next.conversationId ||
            previous.agentName != next.agentName ||
            previous.phase != next.phase ||
            previous.isMuted != next.isMuted ||
            previous.executionTargetLabel != next.executionTargetLabel
    }

    fun formatNotificationTitle(agentName: String): String {
        val name = agentName.trim().ifEmpty { "Amber" }
        return "与 $name 通话中"
    }

    fun formatNotificationContent(
        phase: VoiceCallPhase,
        isMuted: Boolean,
        executionTargetLabel: String,
    ): String {
        val status = if (isMuted) "已静音" else phase.displayTitle
        val target = executionTargetLabel.trim()
        return if (target.isEmpty()) status else "$status · $target"
    }

    fun muteActionLabel(isMuted: Boolean): String = if (isMuted) "取消静音" else "静音"
}

/**
 * Stateful bridge between [VoiceCallUiState] and [VoiceCallKeepAliveController]:
 * - Starts keep-alive immediately on active call entry with a stable call-start timestamp
 * - Coalesces updates so 1s timer ticks and audio-level polls never spam notification IPC
 * - Stops idempotently when the call enters IDLE / FAILED / ENDED
 */
internal class VoiceCallKeepAliveStateSync(
    private val controller: VoiceCallKeepAliveController,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    private var activeCallStartedAtMillis: Long = 0L
    private var lastPublishedState: VoiceCallKeepAliveNotificationState? = null
    private var isRunning: Boolean = false

    @Synchronized
    fun onUiStateChanged(uiState: VoiceCallUiState): Boolean {
        if (VoiceCallForegroundPolicy.shouldKeepAlive(uiState.phase)) {
            if (!isRunning || activeCallStartedAtMillis <= 0L) {
                activeCallStartedAtMillis = nowMillis()
            }
            val next = VoiceCallKeepAliveNotificationState(
                conversationId = uiState.conversationId?.toString().orEmpty(),
                agentName = uiState.agentName,
                phase = uiState.phase,
                isMuted = uiState.isMuted,
                executionTargetLabel = uiState.executionTargetLabel,
                callStartedAtMillis = activeCallStartedAtMillis,
            )
            if (!isRunning || VoiceCallForegroundPolicy.shouldUpdateNotification(lastPublishedState, next)) {
                if (!controller.startOrUpdate(next)) return false
                isRunning = true
                lastPublishedState = next
            }
        } else {
            stopIfNeeded()
        }
        return true
    }

    @Synchronized
    fun stopIfNeeded() {
        if (!isRunning && lastPublishedState == null) return
        isRunning = false
        lastPublishedState = null
        activeCallStartedAtMillis = 0L
        controller.stop()
    }
}

class AndroidVoiceCallKeepAliveController(
    context: Context,
) : VoiceCallKeepAliveController {
    private val appContext = context.applicationContext

    override fun startOrUpdate(state: VoiceCallKeepAliveNotificationState): Boolean =
        VoiceCallForegroundService.startOrUpdate(appContext, state)

    override fun stop() {
        VoiceCallForegroundService.stop()
    }
}

/**
 * Dedicated `microphone|mediaPlayback` Foreground Service keeping Amber voice calls alive
 * while the screen is locked or the phone is in a pocket:
 * - Coexists cleanly with [app.amber.core.service.AgentGenerationForegroundService] (separate ID & channel)
 * - Holds paired [PowerManager.PARTIAL_WAKE_LOCK] + [WifiManager.WifiLock] for call duration
 * - Exposes quiet ongoing `CATEGORY_CALL` notification with Mute/Unmute and Hang Up actions
 */
class VoiceCallForegroundService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val wakeLockRenewRunnable = object : Runnable {
        override fun run() {
            if (activeInstance !== this@VoiceCallForegroundService || desiredState == null) return
            renewWakeLockSlice()
            mainHandler.postDelayed(this, WAKE_LOCK_RENEW_INTERVAL_MS)
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            startRequested = false
            // Even a call hung up before delivery owes Android a foreground promotion.
            val state = desiredState ?: extractState(intent)
            val promotedType = startForegroundCompat(buildNotification(state))
            if (promotedType == null || desiredState == null) {
                stopCallForeground(startId)
                if (promotedType == null && desiredState != null) {
                    resolveSessionManager()?.failWithPermissionError("无法启动语音通话服务，请回到应用后重试。", false)
                }
            } else {
                activeInstance = this
                acquireLocks()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    promotedType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE == 0
                ) {
                    resolveSessionManager()?.showTransientFallbackNotice("系统仅允许后台播放，锁屏后麦克风可能不可用。")
                }
            }
        } else {
            val state = desiredState
            if (state == null) {
                if (!startRequested) stopCallForeground(startId)
                return START_NOT_STICKY
            }
            // An action delivered twice or after a rapid redial belongs to the notification
            // that created it. In particular an old Unmute must never affect a new call.
            val manager = resolveSessionManager()
            if (intent?.data == callActionUri(state) && manager?.uiState?.value?.phase?.isActive == true) {
                when (intent.action) {
                    ACTION_MUTE -> if (!manager.uiState.value.isMuted) manager.toggleMute()
                    ACTION_UNMUTE -> if (manager.uiState.value.isMuted) manager.toggleMute()
                    ACTION_END_CALL -> manager.endCall()
                }
            }
        }
        // The transport is process-owned and cannot be recovered by restarting this service.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        releaseLocks()
        super.onDestroy()
    }

    private fun stopCallForeground(startId: Int? = null) {
        if (activeInstance === this) activeInstance = null
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (startId != null) stopSelf(startId) else stopSelf()
    }

    private fun startForegroundCompat(notification: Notification): Int? {
        val hasRecordAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        val serviceType = VoiceCallForegroundPolicy.resolveForegroundServiceTypeMask(
            sdkInt = Build.VERSION.SDK_INT,
            hasRecordAudioPermission = hasRecordAudio,
        )
        if (!hasRecordAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Log.w(TAG, "RECORD_AUDIO not granted; starting voice FGS without microphone type")
        }

        return runCatching {
            if (serviceType != 0) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            serviceType
        }.getOrElse { primaryError ->
            Log.w(TAG, "Failed to start voice foreground service with type=$serviceType", primaryError)
            // Safe fallback on Android 14+ if microphone FGS type is rejected while in background.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                serviceType != ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            ) {
                runCatching {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                }.getOrElse { fallbackError ->
                    Log.w(TAG, "Fallback mediaPlayback startForeground also failed", fallbackError)
                    null
                }
            } else {
                null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun notifyInPlace(notification: Notification) {
        runCatching {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        }.onFailure { error ->
            Log.w(TAG, "Unable to refresh voice call notification in place", error)
        }
    }

    private fun acquireLocks() {
        renewWakeLockSlice()
        mainHandler.removeCallbacks(wakeLockRenewRunnable)
        mainHandler.postDelayed(wakeLockRenewRunnable, WAKE_LOCK_RENEW_INTERVAL_MS)

        runCatching {
            val existingWifi = wifiLock
            if (existingWifi == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                // Before Android 14 HIGH_PERF also works with the screen off.
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, WIFI_LOCK_TAG)?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } else if (!existingWifi.isHeld) {
                existingWifi.acquire()
            }
        }.onFailure { error ->
            Log.w(TAG, "Unable to acquire WifiLock for voice call", error)
        }
    }

    private fun renewWakeLockSlice() {
        runCatching {
            val existing = wakeLock
            if (existing == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                    setReferenceCounted(false)
                    acquire(WAKE_LOCK_SLICE_TIMEOUT_MS)
                }
            } else {
                // Re-acquire with a bounded timeout so an unexpected process/service stall never holds CPU awake indefinitely.
                existing.acquire(WAKE_LOCK_SLICE_TIMEOUT_MS)
            }
        }.onFailure { error ->
            Log.w(TAG, "Unable to acquire bounded partial WakeLock for voice call", error)
        }
    }

    private fun releaseLocks() {
        mainHandler.removeCallbacks(wakeLockRenewRunnable)
        val wl = wakeLock
        wakeLock = null
        if (wl != null) {
            runCatching {
                if (wl.isHeld) wl.release()
            }.onFailure { error ->
                Log.w(TAG, "Unable to release partial WakeLock", error)
            }
        }

        val wifi = wifiLock
        wifiLock = null
        if (wifi != null) {
            runCatching {
                if (wifi.isHeld) wifi.release()
            }.onFailure { error ->
                Log.w(TAG, "Unable to release WifiLock", error)
            }
        }
    }

    private fun buildNotification(state: VoiceCallKeepAliveNotificationState): Notification {
        val title = VoiceCallForegroundPolicy.formatNotificationTitle(state.agentName)
        val content = VoiceCallForegroundPolicy.formatNotificationContent(
            phase = state.phase,
            isMuted = state.isMuted,
            executionTargetLabel = state.executionTargetLabel,
        )
        val muteAction = NotificationCompat.Action.Builder(
            0,
            VoiceCallForegroundPolicy.muteActionLabel(state.isMuted),
            buildServiceActionPendingIntent(if (state.isMuted) ACTION_UNMUTE else ACTION_MUTE, REQ_TOGGLE_MUTE, state),
        )
            .setAuthenticationRequired(false)
            .build()

        val hangUpAction = NotificationCompat.Action.Builder(
            0,
            "挂断",
            buildServiceActionPendingIntent(ACTION_END_CALL, REQ_END_CALL, state),
        )
            .setAuthenticationRequired(false)
            .build()

        return NotificationCompat.Builder(this, VOICE_CALL_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.amberagent_live_status_icon)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(buildReturnToCallPendingIntent(state.conversationId))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(true)
            .setWhen(state.callStartedAtMillis.takeIf { it > 0L } ?: System.currentTimeMillis())
            .setUsesChronometer(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(muteAction)
            .addAction(hangUpAction)
            .build()
    }

    private fun buildReturnToCallPendingIntent(conversationId: String): PendingIntent {
        val intent = Intent(this, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (conversationId.isNotBlank()) {
                putExtra("conversationId", conversationId)
                putExtra("focus", "conversation")
            }
        }
        return PendingIntent.getActivity(
            this,
            REQ_RETURN_TO_CALL,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun callActionUri(state: VoiceCallKeepAliveNotificationState): Uri =
        Uri.Builder().scheme("amber-call").authority("action").appendPath(state.conversationId)
            .appendPath(state.callStartedAtMillis.toString()).build()

    private fun buildServiceActionPendingIntent(
        action: String, requestCode: Int, state: VoiceCallKeepAliveNotificationState,
    ): PendingIntent {
        val intent = Intent(this, VoiceCallForegroundService::class.java).apply {
            this.action = action
            data = callActionUri(state)
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun extractState(intent: Intent): VoiceCallKeepAliveNotificationState {
        val phaseName = intent.getStringExtra(EXTRA_PHASE)
        val phase = VoiceCallPhase.entries.firstOrNull { it.name == phaseName } ?: VoiceCallPhase.CONNECTING
        return VoiceCallKeepAliveNotificationState(
            conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID).orEmpty(),
            agentName = intent.getStringExtra(EXTRA_AGENT_NAME).orEmpty().ifBlank { "Amber" },
            phase = phase,
            isMuted = intent.getBooleanExtra(EXTRA_IS_MUTED, false),
            executionTargetLabel = intent.getStringExtra(EXTRA_TARGET_LABEL).orEmpty(),
            callStartedAtMillis = intent.getLongExtra(EXTRA_STARTED_AT_MS, System.currentTimeMillis()),
        )
    }

    private fun resolveSessionManager(): VoiceCallSessionManager? = runCatching {
        GlobalContext.getOrNull()?.getOrNull<VoiceCallSessionManager>()
    }.getOrNull()

    companion object {
        private const val TAG = "VoiceCallKeepAlive"
        private const val WAKE_LOCK_TAG = "amber:VoiceCallKeepAlive"
        private const val WIFI_LOCK_TAG = "amber:VoiceCallWifiKeepAlive"
        private const val NOTIFICATION_ID = 4108

        private const val REQ_RETURN_TO_CALL = 41080
        private const val REQ_TOGGLE_MUTE = 41081
        private const val REQ_END_CALL = 41082
        internal const val WAKE_LOCK_SLICE_TIMEOUT_MS = 10L * 60L * 1_000L
        internal const val WAKE_LOCK_RENEW_INTERVAL_MS = 8L * 60L * 1_000L

        internal const val ACTION_START = "app.amber.agent.action.VOICE_CALL_KEEPALIVE_START"
        private const val ACTION_MUTE = "app.amber.agent.action.VOICE_CALL_MUTE"
        private const val ACTION_UNMUTE = "app.amber.agent.action.VOICE_CALL_UNMUTE"
        internal const val ACTION_END_CALL = "app.amber.agent.action.VOICE_CALL_END"

        private const val EXTRA_CONVERSATION_ID = "conversation_id"
        private const val EXTRA_AGENT_NAME = "agent_name"
        private const val EXTRA_PHASE = "phase"
        private const val EXTRA_IS_MUTED = "is_muted"
        private const val EXTRA_TARGET_LABEL = "target_label"
        private const val EXTRA_STARTED_AT_MS = "started_at_ms"

        // Session-manager and Service callbacks are confined to the main thread.
        private var desiredState: VoiceCallKeepAliveNotificationState? = null
        private var startRequested = false
        private var activeInstance: VoiceCallForegroundService? = null

        fun startOrUpdate(context: Context, state: VoiceCallKeepAliveNotificationState): Boolean {
            desiredState = state
            val running = activeInstance
            if (running != null) {
                running.notifyInPlace(running.buildNotification(state))
                return true
            }
            if (startRequested) return true
            val intent = Intent(context, VoiceCallForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CONVERSATION_ID, state.conversationId)
                putExtra(EXTRA_AGENT_NAME, state.agentName)
                putExtra(EXTRA_PHASE, state.phase.name)
                putExtra(EXTRA_IS_MUTED, state.isMuted)
                putExtra(EXTRA_TARGET_LABEL, state.executionTargetLabel)
                putExtra(EXTRA_STARTED_AT_MS, state.callStartedAtMillis)
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
                startRequested = true
                true
            }.getOrElse { error ->
                desiredState = null
                Log.w(TAG, "Unable to start VoiceCallForegroundService", error)
                false
            }
        }

        fun stop() {
            desiredState = null
            activeInstance?.stopCallForeground()
            // If START is in transit, onStartCommand promotes then immediately stops.
        }
    }
}
