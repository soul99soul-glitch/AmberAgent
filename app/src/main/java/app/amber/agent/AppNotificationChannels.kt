package app.amber.agent

import android.app.Application
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat

const val CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID = "chat_completed"
const val CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID = "chat_live_update_v3"
const val VOICE_CALL_NOTIFICATION_CHANNEL_ID = "voice_call_ongoing"
const val VOICE_CALL_INVITATION_CHANNEL_ID = "voice_call_invitation"
const val SCREEN_CAPTURE_NOTIFICATION_CHANNEL_ID = "screen_capture"
const val MEMORY_NOTIFICATION_CHANNEL_ID = "memory_tasks"
// Must match `channel_id` sent by amber-gateway's FCM sender.
const val MAC_GATEWAY_NOTIFICATION_CHANNEL_ID = "mac_gateway"
const val PHONE_USE_RUN_CHANNEL_ID = "phone_use_virtual_run"
const val PROACTIVE_PASSIVE_CHANNEL_ID = "amber_proactive_passive"
const val PROACTIVE_ACTIVE_CHANNEL_ID = "amber_proactive_active"
const val PROACTIVE_URGENT_CHANNEL_ID = "amber_proactive_urgent"


internal fun Application.createNotificationChannel() {
    val notificationManager = NotificationManagerCompat.from(this)
    val chatCompletedChannel = NotificationChannelCompat
        .Builder(
            CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            NotificationManagerCompat.IMPORTANCE_HIGH
        )
        .setName(getString(R.string.notification_channel_chat_completed))
        .setVibrationEnabled(true)
        .build()
    notificationManager.createNotificationChannel(chatCompletedChannel)

    val chatLiveUpdateChannel = NotificationChannelCompat
        .Builder(
            CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            NotificationManagerCompat.IMPORTANCE_DEFAULT
        )
        .setName(getString(R.string.notification_channel_chat_live_update))
        .setVibrationEnabled(false)
        .build()
    notificationManager.createNotificationChannel(chatLiveUpdateChannel)

    val voiceCallChannel = NotificationChannelCompat
        .Builder(
            VOICE_CALL_NOTIFICATION_CHANNEL_ID,
            NotificationManagerCompat.IMPORTANCE_LOW
        )
        .setName(getString(R.string.notification_channel_voice_call))
        .setVibrationEnabled(false)
        .setSound(null, null)
        .setShowBadge(false)
        .build()
    notificationManager.createNotificationChannel(voiceCallChannel)

    val voiceCallInvitationChannel = NotificationChannelCompat
        .Builder(VOICE_CALL_INVITATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
        .setName(getString(R.string.notification_channel_voice_call_invitation))
        .setVibrationEnabled(true)
        .build()
    notificationManager.createNotificationChannel(voiceCallInvitationChannel)

    val screenCaptureChannel = NotificationChannelCompat
        .Builder(SCREEN_CAPTURE_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
        .setName(getString(R.string.notification_channel_screen_capture))
        .setVibrationEnabled(false)
        .setShowBadge(false)
        .build()
    notificationManager.createNotificationChannel(screenCaptureChannel)

    val memoryChannel = NotificationChannelCompat
        .Builder(MEMORY_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
        .setName(getString(R.string.notification_channel_memory_tasks))
        .setVibrationEnabled(false)
        .setShowBadge(false)
        .build()
    notificationManager.createNotificationChannel(memoryChannel)

    val macGatewayChannel = NotificationChannelCompat
        .Builder(MAC_GATEWAY_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
        .setName(getString(R.string.notification_channel_mac_gateway))
        .setVibrationEnabled(true)
        .build()
    notificationManager.createNotificationChannel(macGatewayChannel)

    val phoneUseRunChannel = NotificationChannelCompat
        .Builder(PHONE_USE_RUN_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
        .setName(getString(R.string.notification_channel_phone_use_virtual_run))
        .setVibrationEnabled(false)
        .setShowBadge(false)
        .build()
    notificationManager.createNotificationChannel(phoneUseRunChannel)

    val proactivePassiveChannel = NotificationChannelCompat
        .Builder(PROACTIVE_PASSIVE_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
        .setName(getString(R.string.notification_channel_proactive_passive))
        .setVibrationEnabled(false)
        .setShowBadge(false)
        .build()
    notificationManager.createNotificationChannel(proactivePassiveChannel)

    val proactiveActiveChannel = NotificationChannelCompat
        .Builder(PROACTIVE_ACTIVE_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
        .setName(getString(R.string.notification_channel_proactive_active))
        .setVibrationEnabled(false)
        .setShowBadge(true)
        .build()
    notificationManager.createNotificationChannel(proactiveActiveChannel)

    val proactiveUrgentChannel = NotificationChannelCompat
        .Builder(PROACTIVE_URGENT_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
        .setName(getString(R.string.notification_channel_proactive_urgent))
        .setVibrationEnabled(true)
        .setShowBadge(true)
        .build()
    notificationManager.createNotificationChannel(proactiveUrgentChannel)
}
