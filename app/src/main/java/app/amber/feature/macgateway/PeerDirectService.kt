package app.amber.feature.macgateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import app.amber.agent.R
import app.amber.agent.RouteActivity
import org.koin.core.context.GlobalContext

/**
 * Non-exported `connectedDevice` foreground service hosting active Peer Direct incoming
 * listener and connections once the user enables local device service in foreground (Contract §3).
 *
 * - Never started secretly from background, never borrows `AgentGenerationForegroundService`.
 * - Provides a visible notification with a direct "停止" action that cleanly shuts down the service
 *   and tears down Peer Direct listener/sessions while keeping Cloud intact.
 */
class PeerDirectService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            runCatching {
                GlobalContext.getOrNull()?.getOrNull<MacGatewayRepository>()?.stopPeerDirectServiceFromNotification()
            }
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val statusText = intent?.getStringExtra(EXTRA_STATUS_TEXT)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_STATUS_TEXT
        ensureNotificationChannel()
        val notification = buildNotification(statusText)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: SecurityException) {
            stopAfterRejectedStart(startId)
        } catch (_: IllegalStateException) {
            // The app can leave the foreground between startForegroundService and promotion.
            stopAfterRejectedStart(startId)
        }
        return START_NOT_STICKY
    }

    private fun stopAfterRejectedStart(startId: Int) {
        GlobalContext.getOrNull()?.getOrNull<MacGatewayRepository>()?.onPeerDirectServiceRejectedStart()
        stopSelf(startId)
    }

    override fun onDestroy() {
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "跨端局域网直连",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "显示本机局域网跨端直连待命与活动状态"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, PeerDirectService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.amberagent_live_status_icon)
            .setContentTitle("Amber 跨端直连")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(0, "停止", stopPending)
            .build()
    }

    companion object {
        const val ACTION_START_OR_UPDATE = "app.amber.peerdirect.START_OR_UPDATE"
        const val ACTION_STOP = "app.amber.peerdirect.STOP"
        const val EXTRA_STATUS_TEXT = "status_text"
        private const val CHANNEL_ID = "amber_peer_direct_connected_device"
        private const val NOTIFICATION_ID = 47824
        private const val DEFAULT_STATUS_TEXT = "局域网直连已就绪，可接收已配对设备连接"

        fun startOrUpdate(context: Context, statusText: String = DEFAULT_STATUS_TEXT) {
            val intent = Intent(context, PeerDirectService::class.java).apply {
                action = ACTION_START_OR_UPDATE
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, PeerDirectService::class.java))
            }
        }
    }
}
