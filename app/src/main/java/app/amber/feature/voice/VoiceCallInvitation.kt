package app.amber.feature.voice

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import app.amber.agent.R
import app.amber.agent.RouteActivity
import app.amber.agent.VOICE_CALL_INVITATION_CHANNEL_ID
import kotlin.uuid.Uuid

internal object VoiceCallInvitation {
    private const val NOTIFICATION_ID = 4109
    private const val EXTRA_TOKEN = "amber.voice_call_invitation_token"
    private const val PREFS = "voice_call_invitation"

    fun isForeground(context: Context): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return RouteActivity.isResumed && power?.isInteractive == true &&
            keyguard != null && !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
    }

    fun post(context: Context, conversationId: Uuid): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            (manager.getNotificationChannel(VOICE_CALL_INVITATION_CHANNEL_ID)?.importance
                ?: NotificationManager.IMPORTANCE_NONE) == NotificationManager.IMPORTANCE_NONE
        ) return false

        val token = Uuid.random().toString()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(EXTRA_TOKEN, "$conversationId:$token").apply()
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", conversationId.toString())
            putExtra(EXTRA_TOKEN, token)
        }
        val openCall = PendingIntent.getActivity(
            context, NOTIFICATION_ID, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_ONE_SHOT,
        )
        val notification = NotificationCompat.Builder(context, VOICE_CALL_INVITATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.amberagent_live_status_icon)
            .setContentTitle(context.getString(R.string.voice_call_invitation_title))
            .setContentText(context.getString(R.string.voice_call_invitation_body))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openCall)
            .setAutoCancel(true)
            .build()
        return try {
            manager.notify(NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            prefs.edit().remove(EXTRA_TOKEN).apply()
            openCall.cancel()
            false
        }
    }

    fun consume(context: Context, intent: Intent): Uuid? {
        val token = intent.getStringExtra(EXTRA_TOKEN) ?: return null
        val conversationId = Uuid.parseOrNull(intent.getStringExtra("conversationId").orEmpty()) ?: return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // RouteActivity is exported. Only a matching, one-use invitation may start the mic.
        if (prefs.getString(EXTRA_TOKEN, null) != "$conversationId:$token") return null
        prefs.edit().remove(EXTRA_TOKEN).apply()
        return conversationId
    }
}
